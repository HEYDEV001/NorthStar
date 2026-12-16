package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The business's FAQ in {@code faq_entries} (step 4.3a; workflow-spec.md section 11, data-model.md section 4): the only
 * source the AI may answer from. An active entry is an approved one; an entry is deactivated, never deleted. Native SQL
 * with bind parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction; another
 * business's entry is a 404 like a missing one (P9).
 *
 * <p>Every write first takes a transaction advisory lock for the business's FAQ, so two admins saving at once cannot
 * pass {@value #MAX_ACTIVE} active entries, and an edit compares with the entry as the one before it left it.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class FaqEntries {

    /** The most active entries a business has: every one is sent with every turn. */
    static final int MAX_ACTIVE = 50;

    static final String CREATED = "faq_entry.created";
    static final String UPDATED = "faq_entry.updated";
    static final String DEACTIVATED = "faq_entry.deactivated";
    static final String REACTIVATED = "faq_entry.reactivated";

    private static final String TABLE = "faq_entries";

    // The same key form as the workflows' lock: a namespace and the tenant.
    private static final String LOCK = """
            select pg_catalog.pg_advisory_xact_lock(
              pg_catalog.hashtext('northstar.faq_entries'), pg_catalog.hashtext(cast(? as text)))""";

    private static final String COLUMNS =
            "id, question, answer, is_active, updated_by_membership_id, created_at, updated_at";

    private static final String ALL =
            "select " + COLUMNS + " from northstar.faq_entries where tenant_id = ? order by created_at, id";

    private static final String ONE =
            "select " + COLUMNS + " from northstar.faq_entries where tenant_id = ? and id = ?";

    private static final String ACTIVE = """
            select question, answer from northstar.faq_entries where tenant_id = ? and is_active
            order by created_at, id""";

    private static final String ACTIVE_COUNT = """
            select count(*) from northstar.faq_entries where tenant_id = ? and is_active""";

    private static final String INSERT = """
            insert into northstar.faq_entries (id, tenant_id, question, answer, updated_by_membership_id)
            values (?, ?, ?, ?, ?)""";

    private static final String UPDATE = """
            update northstar.faq_entries
            set question = ?, answer = ?, is_active = ?, updated_by_membership_id = ?
            where tenant_id = ? and id = ?""";

    private static final RowMapper<FaqEntryView> ROW = (rs, row) -> new FaqEntryView(
            rs.getObject("id", UUID.class),
            rs.getString("question"),
            rs.getString("answer"),
            rs.getBoolean("is_active"),
            rs.getObject("updated_by_membership_id", UUID.class),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    private final JdbcClient jdbc;
    private final AuditTrail audit;
    private final TenantDirectory tenants;

    FaqEntries(JdbcClient jdbc, AuditTrail audit, TenantDirectory tenants) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.tenants = tenants;
    }

    /** Every entry, active or not, oldest first. */
    List<FaqEntryView> list() {
        return jdbc.sql(ALL).param(tenant()).query(ROW).list();
    }

    /** The approved entries, oldest first (step 4.3b): what every turn is sent, and all the AI may answer from. */
    List<AiService.FaqEntry> active() {
        return jdbc.sql(ACTIVE)
                .param(tenant())
                .query((rs, row) -> new AiService.FaqEntry(rs.getString(1), rs.getString(2)))
                .list();
    }

    FaqEntryView get(UUID id) {
        return jdbc.sql(ONE)
                .param(tenant())
                .param(id)
                .query(ROW)
                .optional()
                .orElseThrow(() -> new NotFoundException("faq_entry", id));
    }

    /** A new entry with this ID, active; 409 {@code faq_limit_reached} with {@value #MAX_ACTIVE} active already. */
    FaqEntryView create(UUID id, String question, String answer) {
        UUID tenant = tenant();
        lock(tenant);
        requireRoom(tenant);
        jdbc.sql(INSERT)
                .param(id)
                .param(tenant)
                .param(question)
                .param(answer)
                .param(editor())
                .update();
        audit.record(CREATED, TABLE, id);
        return get(id);
    }

    /**
     * Saves the entry as given, or nothing when it is that already; 409 {@code faq_limit_reached} when it would be
     * reactivated with {@value #MAX_ACTIVE} active already.
     */
    FaqEntryView update(UUID id, String question, String answer, boolean active) {
        UUID tenant = tenant();
        lock(tenant);
        FaqEntryView before = get(id);
        boolean textChanged =
                !before.question().equals(question) || !before.answer().equals(answer);
        boolean activeChanged = before.isActive() != active;
        if (!textChanged && !activeChanged) return before;
        if (activeChanged && active) requireRoom(tenant);
        jdbc.sql(UPDATE)
                .param(question)
                .param(answer)
                .param(active)
                .param(editor())
                .param(tenant)
                .param(id)
                .update();
        if (textChanged) audit.record(UPDATED, TABLE, id);
        if (activeChanged) audit.record(active ? REACTIVATED : DEACTIVATED, TABLE, id);
        return get(id);
    }

    private void lock(UUID tenant) {
        jdbc.sql(LOCK).param(tenant).query((rs, row) -> true).single();
    }

    private void requireRoom(UUID tenant) {
        long active = jdbc.sql(ACTIVE_COUNT).param(tenant).query(Long.class).single();
        if (active >= MAX_ACTIVE) {
            throw new ConflictException("faq_limit_reached", "An FAQ has at most " + MAX_ACTIVE + " active entries");
        }
    }

    private UUID editor() {
        return tenants.currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
