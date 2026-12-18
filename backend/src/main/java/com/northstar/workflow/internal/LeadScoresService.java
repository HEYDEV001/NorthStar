package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * {@link LeadScores} (step 4.6b). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction. The lead's row is locked before its stage entry is read, so a move
 * committed while the model was answering is seen, and the score is used once. Logs carry IDs and the band only, never
 * the score's reasons.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadScoresService implements LeadScores {

    private static final Logger log = LoggerFactory.getLogger(LeadScoresService.class);

    private static final String RECORDED = """
            select exists (
              select from northstar.lead_score_history where tenant_id = ? and lead_id = ? and action_id = ?)""";

    private static final String WHERE = """
            select stage, stage_entry_id, previous_stage_entry_id from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String UPDATE_LEAD = """
            update northstar.leads
            set score = ?, band = ?, score_reasons = cast(? as jsonb), version = version + 1
            where tenant_id = ? and id = ? and version = ? and deleted_at is null""";

    private static final String INSERT = """
            insert into northstar.lead_score_history
              (tenant_id, lead_id, score, band, reasons, model, prompt_version, stage_entry_id, action_id)
            values (?, ?, ?, ?, cast(? as jsonb), ?, ?, ?, ?)""";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final StageChanges changes;

    LeadScoresService(JdbcClient jdbc, StageChanges changes) {
        this.jdbc = jdbc;
        this.changes = changes;
    }

    @Override
    public Optional<String> check(UUID leadId, UUID stageEntryId, UUID actionId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(stageEntryId, "stageEntryId");
        Objects.requireNonNull(actionId, "actionId");
        UUID tenant = requireSystem();
        if (recorded(tenant, leadId, actionId)) return Optional.of(ALREADY_SCORED);
        Optional<Where> where = jdbc.sql(WHERE)
                .param(tenant)
                .param(leadId)
                .query((row, n) -> new Where(
                        row.getString("stage"),
                        row.getObject("stage_entry_id", UUID.class),
                        row.getObject("previous_stage_entry_id", UUID.class)))
                .optional();
        if (where.isEmpty()) return Optional.of(NOT_FOUND);
        return where.get().in(stageEntryId) ? Optional.empty() : Optional.of(STALE_ENTRY);
    }

    @Override
    public Outcome save(Score score) {
        Objects.requireNonNull(score, "score");
        UUID tenant = requireSystem();
        Order order = score.order();
        Optional<LeadRow> locked = changes.lock(tenant, order.leadId());
        if (locked.isEmpty()) return skipped(score, NOT_FOUND);
        LeadRow lead = locked.get();
        if (recorded(tenant, order.leadId(), score.actionId())) return skipped(score, ALREADY_SCORED);
        if (!new Where(lead.stage(), lead.stageEntryId(), lead.previousStageEntryId()).in(order.stageEntryId())) {
            return skipped(score, STALE_ENTRY);
        }

        Band band = order.thresholds().band(score.score());
        ArrayNode reasons = JSON.createArrayNode();
        score.reasons().forEach(reason -> reasons.add(reason.code()));
        String reasonsJson = JSON.writeValueAsString(reasons);
        int updated = jdbc.sql(UPDATE_LEAD)
                .param(score.score())
                .param(band.code())
                .param(reasonsJson)
                .param(tenant)
                .param(order.leadId())
                .param(lead.version())
                .update();
        // The row is locked at the version read, so nothing can have changed it (P7).
        if (updated != 1) throw new IllegalStateException("A locked lead changed while its score was saved");
        jdbc.sql(INSERT)
                .param(tenant)
                .param(order.leadId())
                .param(score.score())
                .param(band.code())
                .param(reasonsJson)
                .param(score.model())
                .param(score.promptVersion())
                .param(order.stageEntryId())
                .param(score.actionId())
                .update();
        int version = lead.version() + 1;
        log.info(
                "lead.score_saved lead_id={} action_id={} band={} lead_version={}",
                order.leadId(),
                score.actionId(),
                band.code(),
                version);
        return new Saved(band, version);
    }

    /** Where the lead is: its stage, its stage entry, and the entry it left for Needs Human (null elsewhere). */
    private record Where(String stage, UUID stageEntryId, UUID previousStageEntryId) {

        /** In this stage entry, or in Needs Human having left from it (section 11). */
        boolean in(UUID entry) {
            if (entry.equals(stageEntryId)) return true;
            return ConfigFormatV1.NEEDS_HUMAN.equals(stage) && entry.equals(previousStageEntryId);
        }
    }

    private boolean recorded(UUID tenant, UUID leadId, UUID actionId) {
        return Boolean.TRUE.equals(jdbc.sql(RECORDED)
                .param(tenant)
                .param(leadId)
                .param(actionId)
                .query(Boolean.class)
                .single());
    }

    private static Skipped skipped(Score score, String code) {
        log.info(
                "lead.score_not_saved lead_id={} action_id={} reason={}",
                score.order().leadId(),
                score.actionId(),
                code);
        return new Skipped(code);
    }

    private static UUID requireSystem() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor scores a lead");
        return context.tenantId();
    }
}
