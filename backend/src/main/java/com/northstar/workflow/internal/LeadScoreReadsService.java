package com.northstar.workflow.internal;

import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadScoreReads;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link LeadScoreReads} (step 4.8, workflow-spec.md section 11, The score dashboard). MANDATORY: every call joins the
 * caller's transaction. Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7). No query names
 * an assignee: RLS ({@code leads_staff_assigned}, {@code notes}' and {@code lead_score_history}'s staff policies) is what
 * narrows a staff member's figures to their own leads (P11). Reads only; it locks nothing.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadScoreReadsService implements LeadScoreReads {

    private static final JsonMapper REASONS_JSON = JsonMapper.builder().build();

    // The range's leads by band and origin, read by leads_score_dashboard (tenant, band, created_at): each band named,
    // then those with none, so all three columns bound the index scan (Postgres 17 skips no column it is not given).
    // The
    // check on band allows only these four and null, so the two parts are every lead once.
    static final String SUMMARY = """
            select band, origin, count(*) as leads, count(score) as scored, coalesce(sum(score), 0) as score_sum
            from (
              select band, origin, score from northstar.leads
              where tenant_id = ? and band = any (array['hot', 'warm', 'cold', 'junk'])
                and created_at >= ? and created_at < ? and deleted_at is null
              union all
              select band, origin, score from northstar.leads
              where tenant_id = ? and band is null and created_at >= ? and created_at < ? and deleted_at is null
            ) l
            group by band, origin""";

    // The open Hot leads with no logged call (leads_score_dashboard for the band, notes_by_lead for the calls).
    static final String HOT_WITHOUT_CALL = """
            select l.id, l.conversation_id, l.created_at
            from northstar.leads l
            where l.tenant_id = ? and l.band = 'hot' and l.closed_at is null and l.deleted_at is null
              and not exists (
                select from northstar.notes n
                where n.tenant_id = ? and n.lead_id = l.id and n.kind = 'call' and n.deleted_at is null)
            order by l.created_at, l.id""";

    static final String LEAD_VISIBLE = """
            select exists (select from northstar.leads where tenant_id = ? and id = ? and deleted_at is null)""";

    // A lead's scores, newest first (lead_score_history_by_lead), after a position; one more than asked, to know a next
    // page exists.
    static final String HISTORY = """
            select id, score, band, reasons::text as reasons, created_at
            from northstar.lead_score_history
            where tenant_id = ? and lead_id = ?
              and (cast(? as timestamptz) is null or (created_at, id) < (cast(? as timestamptz), cast(? as uuid)))
            order by created_at desc, id desc
            limit ?""";

    private final JdbcClient jdbc;

    LeadScoreReadsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Summary summary(Instant from, Instant until) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(until, "until");
        if (!from.isBefore(until)) throw new IllegalArgumentException("A range starts before it ends");
        UUID tenant = member().tenantId();
        Map<String, Long> bands = new HashMap<>();
        Map<String, long[]> sources = new HashMap<>();
        OffsetDateTime start = OffsetDateTime.ofInstant(from, ZoneOffset.UTC);
        OffsetDateTime end = OffsetDateTime.ofInstant(until, ZoneOffset.UTC);
        jdbc.sql(SUMMARY)
                .param(tenant)
                .param(start)
                .param(end)
                .param(tenant)
                .param(start)
                .param(end)
                .query(row -> {
                    String band = row.getString("band");
                    long leads = row.getLong("leads");
                    bands.merge(band == null ? "unscored" : band, leads, Long::sum);
                    long[] source = sources.computeIfAbsent(row.getString("origin"), o -> new long[3]);
                    source[0] += leads;
                    source[1] += row.getLong("scored");
                    source[2] += row.getLong("score_sum");
                });
        List<SourceStats> stats = new ArrayList<>();
        for (String origin : ORIGINS) {
            long[] source = sources.getOrDefault(origin, new long[3]);
            stats.add(new SourceStats(origin, source[0], source[1], source[2]));
        }
        if (!ORIGINS.containsAll(sources.keySet()))
            throw new IllegalStateException("A stored origin is one the dashboard lists");
        return new Summary(
                bands.getOrDefault("hot", 0L),
                bands.getOrDefault("warm", 0L),
                bands.getOrDefault("cold", 0L),
                bands.getOrDefault("junk", 0L),
                bands.getOrDefault("unscored", 0L),
                stats);
    }

    @Override
    public List<HotLead> hotLeadsWithoutCall() {
        UUID tenant = member().tenantId();
        return jdbc.sql(HOT_WITHOUT_CALL)
                .param(tenant)
                .param(tenant)
                .query((row, n) -> new HotLead(
                        row.getObject("id", UUID.class),
                        row.getObject("conversation_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    @Override
    public Optional<HistoryPage> history(UUID leadId, Position after, int limit) {
        Objects.requireNonNull(leadId, "leadId");
        if (limit < 1 || limit > MAX_HISTORY_PAGE)
            throw new IllegalArgumentException("A page holds 1 to " + MAX_HISTORY_PAGE + " scores");
        UUID tenant = member().tenantId();
        if (!Boolean.TRUE.equals(jdbc.sql(LEAD_VISIBLE)
                .param(tenant)
                .param(leadId)
                .query(Boolean.class)
                .single())) {
            return Optional.empty();
        }
        OffsetDateTime at = after == null ? null : OffsetDateTime.ofInstant(after.createdAt(), ZoneOffset.UTC);
        List<HistoryEntry> entries = jdbc.sql(HISTORY)
                .param(tenant)
                .param(leadId)
                .param(at)
                .param(at)
                .param(after == null ? null : after.id())
                .param(limit + 1)
                .query(LeadScoreReadsService::entry)
                .list();
        Position next = null;
        if (entries.size() > limit) {
            entries = entries.subList(0, limit);
            HistoryEntry last = entries.getLast();
            next = new Position(last.createdAt(), last.id());
        }
        return Optional.of(new HistoryPage(entries, next));
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("The score dashboard is read by admins and staff only");
        }
        return context;
    }

    private static HistoryEntry entry(ResultSet row, int n) throws SQLException {
        return new HistoryEntry(
                row.getObject("id", UUID.class),
                row.getInt("score"),
                row.getString("band"),
                reasons(row.getString("reasons")),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    /** A history row's reasons: an array of codes, as its check keeps them. */
    private static List<String> reasons(String json) {
        JsonNode reasons = REASONS_JSON.readTree(json);
        if (!reasons.isArray()) throw new IllegalStateException("Stored reasons are an array");
        List<String> codes = new ArrayList<>();
        for (JsonNode reason : reasons) {
            if (!reason.isString()) throw new IllegalStateException("A stored reason is a code");
            codes.add(reason.stringValue());
        }
        return codes;
    }
}
