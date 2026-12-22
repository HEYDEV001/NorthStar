package com.northstar;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One valid row per tenant table, for the cross-tenant suite (step 1.14). Generic seeding cannot satisfy check
 * constraints and composite foreign keys reliably, so each tenant table has a one-line fixture here. The suite reads
 * every table with tenant_id from the catalogue and fails, naming the table, when one has no fixture or a fixture names
 * a table that no longer exists: a new tenant table is never silently left out.
 *
 * <p>Rows a staff member could be restricted from (leads and their events and timeline rows, conversations and their
 * messages, contacts and their sources, which staff see through an assigned conversation, and request keys) are
 * assigned to the tenant's staff member, so every role has a row of its own tenant to see.
 */
final class TenantFixtures {

    /** A tenant with an admin and a staff member, the people every fixture can refer to. */
    record Side(UUID tenantId, UUID adminUser, UUID adminMembership, UUID staffUser, UUID staffMembership) {}

    /**
     * Tables staff never see a row of, their own tenant's included (step 3.11: a migration's answer; step 4.2: the
     * record of an AI turn's parts; step 4.3a: the FAQ), so the suite's positive control expects none for staff. Admins and the system actor still see their own tenant's row.
     */
    static final java.util.Set<String> ADMIN_ONLY =
            java.util.Set.of("northstar.workflow_migrations", "northstar.ai_tool_calls", "northstar.faq_entries");

    /**
     * Tables whose rows only the member who wrote them sees, and the system actor (step 6.2a: a Google connect attempt).
     * Each fixture is the staff member's, so the positive control expects none for the admin.
     */
    static final java.util.Set<String> STARTER_ONLY = java.util.Set.of("northstar.google_connect_attempts");

    /** Table name → seed one row for this side, returning its id. */
    static final Map<String, BiFunction<Side, Seeding, UUID>> FIXTURES = Map.ofEntries(
            Map.entry("northstar.memberships", (side, seed) -> side.staffMembership()),
            Map.entry(
                    "northstar.invites",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.invites (tenant_id, email, role, token_hash, invited_by)
                    values (:t, :email, 'staff', :hash, :by) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "email", "fixture-" + UUID.randomUUID() + "@example.com",
                                    "hash", (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""),
                                    "by", side.adminMembership()))),
            Map.entry(
                    "northstar.audit_log",
                    (side, seed) -> seed.returningId("""
                    insert into northstar.audit_log (tenant_id, actor_user_id, action)
                    values (:t, :actor, 'fixture.seeded') returning id""", Map.of("t", side.tenantId(), "actor", side.adminUser()))),
            Map.entry(
                    "northstar.staff_skills",
                    (side, seed) -> seed.returningId("""
                    insert into northstar.staff_skills (tenant_id, membership_id, skill)
                    values (:t, :m, 'drone') returning id""", Map.of("t", side.tenantId(), "m", side.staffMembership()))),
            Map.entry(
                    "northstar.staff_leave",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.staff_leave (tenant_id, membership_id, starts_on, ends_on, created_by)
                    values (:t, :m, current_date, current_date + 1, :by) returning id""",
                            Map.of("t", side.tenantId(), "m", side.staffMembership(), "by", side.adminMembership()))),
            Map.entry(
                    "northstar.actions",
                    (side, seed) ->
                            seed.returningId("""
                    insert into northstar.actions (tenant_id, type, status, idempotency_key, mode, next_attempt_at)
                    values (:t, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day') returning id""", Map.of("t", side.tenantId(), "key", "fixture:" + UUID.randomUUID()))),
            Map.entry("northstar.contacts", (side, seed) -> staffContact(side, seed)),
            Map.entry("northstar.workflows", (side, seed) -> seed.returningId("""
                    insert into northstar.workflows (tenant_id, name) values (:t, 'Fixture workflow') returning id""", Map.of("t", side.tenantId()))),
            Map.entry("northstar.workflow_versions", (side, seed) -> seed.data().workflowVersion(side.tenantId())),
            Map.entry(
                    "northstar.leads",
                    (side, seed) -> seed.data()
                            .lead(
                                    side.tenantId(),
                                    seed.data().workflowVersion(side.tenantId()),
                                    side.staffMembership())),
            // Step 2.1a. The credential is checked through secrets_user, the only login that may use its schema.
            Map.entry(
                    "secrets.integration_credentials",
                    (side, seed) -> seed.data().credential(side.tenantId())),
            Map.entry(
                    "northstar.integrations",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.integrations (tenant_id, provider, status, credential_id)
                    values (:t, 'whatsapp', 'connected', :c) returning id""", Map.of("t", side.tenantId(), "c", seed.data().credential(side.tenantId())))),
            Map.entry("northstar.whatsapp_accounts", (side, seed) -> seed.data().whatsAppAccount(side.tenantId())),
            Map.entry(
                    "northstar.webhook_events",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.webhook_events (tenant_id, provider, provider_event_id, payload)
                    values (:t, 'whatsapp', :event, '{}') returning id""", Map.of("t", side.tenantId(), "event", "wamid.fixture-" + UUID.randomUUID()))),
            // Step 2.3.
            Map.entry(
                    "northstar.conversations",
                    (side, seed) -> seed.data()
                            .conversation(
                                    side.tenantId(), seed.data().contact(side.tenantId()), side.staffMembership())),
            Map.entry(
                    "northstar.messages",
                    (side, seed) -> seed.data()
                            .message(
                                    side.tenantId(),
                                    seed.data()
                                            .conversation(
                                                    side.tenantId(),
                                                    seed.data().contact(side.tenantId()),
                                                    side.staffMembership()))),
            Map.entry("northstar.message_templates", (side, seed) -> seed.data().messageTemplate(side.tenantId())),
            Map.entry(
                    "northstar.contact_sources",
                    (side, seed) ->
                            seed.returningId("""
                    insert into northstar.contact_sources (tenant_id, contact_id, source)
                    values (:t, :contact, 'direct') returning id""", Map.of("t", side.tenantId(), "contact", staffContact(side, seed)))),
            // Step 2.4a: an engine event on the staff member's lead, which is how staff see one.
            Map.entry(
                    "northstar.events",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.events (tenant_id, lead_id, type, dedupe_key)
                    values (:t, :lead, 'message.received', :key) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership()),
                                    "key", "fixture:" + UUID.randomUUID()))),
            // Step 3.5a: a step run of the staff member's lead, which is how staff see one, recorded by the engine.
            Map.entry(
                    "northstar.step_runs",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.step_runs
                      (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status)
                    values (:t, :lead, gen_random_uuid(), 'quoted', 0, 'quote', 'started') returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership())))),
            // Step 3.6a: a timer of the staff member's lead, which is how staff see one, scheduled by the engine.
            Map.entry(
                    "northstar.timers",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.timers
                      (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                       job_id)
                    values (:t, :lead, gen_random_uuid(), 'follow_up', :key, 1, now(), now(), now(),
                            gen_random_uuid())
                    returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership()),
                                    "key", "fixture:" + UUID.randomUUID()))),
            // Step 3.3: a row on the staff member's lead, which is how staff see one, recorded by the system.
            Map.entry(
                    "northstar.timeline_events",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.timeline_events
                      (tenant_id, lead_id, contact_id, type, actor_type, summary, data)
                    select tenant_id, id, contact_id, 'stage_changed', 'system', 'exit', '{}'
                    from northstar.leads where id = :lead
                    returning id""",
                            Map.of(
                                    "lead",
                                    seed.data()
                                            .lead(
                                                    side.tenantId(),
                                                    seed.data().workflowVersion(side.tenantId()),
                                                    side.staffMembership())))),
            // Step 3.9b: the staff member's note on their own lead, which is how staff see one.
            Map.entry(
                    "northstar.notes",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.notes (tenant_id, lead_id, kind, body, author_membership_id)
                    values (:t, :lead, 'note', 'Fixture note', :m) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership())))),
            // Step 3.9b: the staff member's task on their own lead, which is how staff see one.
            Map.entry(
                    "northstar.tasks",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.tasks (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id)
                    values (:t, :lead, 'Fixture task', :m, :m) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership())))),
            // Step 3.8a: the staff member's acknowledgement of an item of their own lead, which is how staff see one.
            Map.entry(
                    "northstar.attention_acknowledgements",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.attention_acknowledgements (tenant_id, kind, ref_id, lead_id, membership_id)
                    values (:t, 'event_failed', gen_random_uuid(), :lead, :m) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "lead",
                                            seed.data()
                                                    .lead(
                                                            side.tenantId(),
                                                            seed.data().workflowVersion(side.tenantId()),
                                                            side.staffMembership())))),
            // Step 3.11: an admin's migration's answer (staff see none).
            Map.entry("northstar.workflow_migrations", (side, seed) -> {
                UUID version = seed.data().workflowVersion(side.tenantId());
                return seed.returningId("""
                    insert into northstar.workflow_migrations
                      (id, tenant_id, workflow_id, target_version_id, membership_id, answer)
                    select gen_random_uuid(), :t, workflow_id, id, :m, '{"remaining": 0}'
                    from northstar.workflow_versions where id = :v returning id""", Map.of("t", side.tenantId(), "m", side.adminMembership(), "v", version));
            }),
            // Step 4.2: the record of a part of an AI turn on the staff member's lead (staff still see none).
            Map.entry("northstar.ai_tool_calls", (side, seed) -> {
                UUID lead = seed.data()
                        .lead(side.tenantId(), seed.data().workflowVersion(side.tenantId()), side.staffMembership());
                UUID action = seed.returningId(
                        """
                    insert into northstar.actions (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                    values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day') returning id""", Map.of("t", side.tenantId(), "lead", lead, "key", "fixture:" + UUID.randomUUID()));
                return seed.returningId("""
                    insert into northstar.ai_tool_calls
                      (tenant_id, lead_id, action_id, attempt, part_index, kind, name, stage, stage_entry_id, outcome,
                       code, model, prompt_version)
                    values (:t, :lead, :action, 1, 0, 'field', 'service', 'qualifying', gen_random_uuid(), 'accepted',
                            null, 'fixture-model', 'v1') returning id""", Map.of("t", side.tenantId(), "lead", lead, "action", action));
            }),
            // Step 4.4a: a field value on the staff member's lead, which is how staff see one, set by a member.
            Map.entry("northstar.lead_fields", (side, seed) -> {
                UUID lead = seed.data()
                        .lead(side.tenantId(), seed.data().workflowVersion(side.tenantId()), side.staffMembership());
                return seed.returningId("""
                    insert into northstar.lead_fields (tenant_id, lead_id, field, value, set_by, outcome)
                    values (:t, :lead, 'service', '"Fixture service"', 'staff', 'accepted') returning id""", Map.of("t", side.tenantId(), "lead", lead));
            }),
            // Step 4.6b: a score of the staff member's lead, which is how staff see one, written by the system actor.
            Map.entry("northstar.lead_score_history", (side, seed) -> {
                UUID lead = seed.data()
                        .lead(side.tenantId(), seed.data().workflowVersion(side.tenantId()), side.staffMembership());
                UUID action = seed.returningId(
                        """
                    insert into northstar.actions (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                    values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day') returning id""", Map.of("t", side.tenantId(), "lead", lead, "key", "fixture:" + UUID.randomUUID()));
                return seed.returningId("""
                    insert into northstar.lead_score_history
                      (tenant_id, lead_id, score, band, reasons, model, prompt_version, stage_entry_id, action_id)
                    values (:t, :lead, 80, 'hot', '["clear_needs"]', 'fixture-model', 'scoring/1', gen_random_uuid(),
                            :action) returning id""", Map.of("t", side.tenantId(), "lead", lead, "action", action));
            }),
            // Step 4.5b: a voice note's transcript in the staff member's conversation, which is how staff see one,
            // written
            // by the system actor.
            Map.entry("northstar.media_texts", (side, seed) -> {
                UUID message = seed.data()
                        .message(
                                side.tenantId(),
                                seed.data()
                                        .conversation(
                                                side.tenantId(),
                                                seed.data().contact(side.tenantId()),
                                                side.staffMembership()));
                return seed.returningId("""
                    insert into northstar.media_texts (tenant_id, message_id, kind, text, model)
                    values (:t, :message, 'transcript', 'Fixture transcript', 'fixture-model') returning id""", Map.of("t", side.tenantId(), "message", message));
            }),
            // Step 4.3a: an entry of the business's FAQ (staff see none).
            Map.entry(
                    "northstar.faq_entries",
                    (side, seed) -> seed.returningId("""
                    insert into northstar.faq_entries (tenant_id, question, answer, updated_by_membership_id)
                    values (:t, 'Fixture question', 'Fixture answer', :m) returning id""", Map.of("t", side.tenantId(), "m", side.adminMembership()))),
            // Steps 6.1a and 6.1c: the staff member's own Google connection and busy time, and their seats in holds and
            // appointments, which is how staff see those. Each is on a day of its own, as one member's never overlap.
            Map.entry(
                    "northstar.calendar_connections",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.calendar_connections (tenant_id, membership_id, credential_id, status)
                    values (:t, :m, :c, 'connected') returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "c", seed.data().credential(side.tenantId())))),
            // Step 6.2a: the staff member's attempt to connect their own calendar, which only they see. The state's
            // hash and the verifier are fixture values; the database sets the expiry.
            Map.entry(
                    "northstar.google_connect_attempts",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.google_connect_attempts
                      (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
                    values (:t, :m, :m, :hash, :verifier, 'started') returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "hash", (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""),
                                    "verifier",
                                            "fixture-verifier-"
                                                    + UUID.randomUUID()
                                                            .toString()
                                                            .replace("-", "")))),
            Map.entry(
                    "northstar.busy_blocks",
                    (side, seed) -> seed.returningId("""
                    insert into northstar.busy_blocks (tenant_id, membership_id, starts_at, ends_at, source)
                    values (:t, :m, now(), now() + interval '1 hour', 'google') returning id""", Map.of("t", side.tenantId(), "m", side.staffMembership()))),
            Map.entry("northstar.slot_holds", (side, seed) -> staffHold(side, seed, 1)),
            Map.entry(
                    "northstar.slot_hold_members",
                    (side, seed) -> seed.returningId(
                            "select id from northstar.slot_hold_members where slot_hold_id = :h",
                            Map.of("h", staffHold(side, seed, 2)))),
            Map.entry("northstar.appointments", (side, seed) -> staffAppointment(side, seed, 1)),
            Map.entry(
                    "northstar.appointment_members",
                    (side, seed) -> seed.returningId(
                            "select id from northstar.appointment_members where appointment_id = :a",
                            Map.of("a", staffAppointment(side, seed, 3)))),
            Map.entry(
                    "northstar.appointment_assignments",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.appointment_assignments
                      (tenant_id, appointment_id, seat, to_membership_id, reason)
                    values (:t, :a, 1, :m, 'auto_assigned') returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "a", staffAppointment(side, seed, 2)))),
            // Step 2.10: the staff member's own key, which is how staff see one.
            Map.entry(
                    "northstar.request_keys",
                    (side, seed) -> seed.returningId(
                            """
                    insert into northstar.request_keys
                      (tenant_id, membership_id, operation, idempotency_key, request_hash, target_id)
                    values (:t, :m, 'lead.create', :key, :hash, gen_random_uuid()) returning id""",
                            Map.of(
                                    "t", side.tenantId(),
                                    "m", side.staffMembership(),
                                    "key", "fixture-" + UUID.randomUUID(),
                                    "hash", (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "")))));

    /** A contact the tenant's staff member sees: its conversation is assigned to them (step 2.3). */
    private static UUID staffContact(Side side, Seeding seed) {
        UUID contact = seed.data().contact(side.tenantId());
        seed.data().conversation(side.tenantId(), contact, side.staffMembership());
        return contact;
    }

    private static UUID staffLead(Side side, Seeding seed) {
        return seed.data().lead(side.tenantId(), seed.data().workflowVersion(side.tenantId()), side.staffMembership());
    }

    /** An hour held for the staff member, this many days from now (step 6.1c). */
    private static UUID staffHold(Side side, Seeding seed, int daysAhead) {
        Instant start = Instant.now().plus(Duration.ofDays(daysAhead));
        return seed.data()
                .slotHold(
                        side.tenantId(),
                        staffLead(side, seed),
                        start,
                        start.plus(Duration.ofHours(1)),
                        side.staffMembership());
    }

    /** An hour's job for the staff member, this many days from now (step 6.1a). */
    private static UUID staffAppointment(Side side, Seeding seed, int daysAhead) {
        Instant start = Instant.now().plus(Duration.ofDays(daysAhead));
        return seed.data()
                .appointment(
                        side.tenantId(),
                        staffLead(side, seed),
                        start,
                        start.plus(Duration.ofHours(1)),
                        side.staffMembership());
    }

    /** What a fixture seeds with: admin SQL (bypassing RLS) and the shared test data helpers. */
    record Seeding(JdbcClient admin, TestData data) {

        UUID returningId(String sql, Map<String, ?> params) {
            JdbcClient.StatementSpec statement = admin.sql(sql);
            for (Map.Entry<String, ?> param : params.entrySet()) {
                statement = statement.param(param.getKey(), param.getValue());
            }
            return statement.query(UUID.class).single();
        }
    }

    private TenantFixtures() {}

    /** A new tenant with its admin and staff member. */
    static Side newSide(TestData data) {
        TestData.Member admin = data.member("admin");
        UUID staffUser = data.user();
        UUID staffMembership = data.membership(admin.tenantId(), staffUser, "staff", "active");
        return new Side(admin.tenantId(), admin.userId(), admin.membershipId(), staffUser, staffMembership);
    }
}
