package com.northstar;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Fixtures written as postgres, which bypasses RLS, so tests can set up several tenants at once. Random IDs and slugs
 * keep tests independent in the shared database.
 */
public final class TestData {

    private final JdbcClient admin;

    public TestData(PostgresAdmin postgres) {
        this.admin = postgres.jdbc();
    }

    public UUID tenant() {
        UUID id = UUID.randomUUID();
        admin.sql("insert into northstar.tenants (id, name, slug) values (:id, 'Test business', :slug)")
                .param("id", id)
                .param("slug", "slug-" + id)
                .update();
        return id;
    }

    public UUID user() {
        UUID id = UUID.randomUUID();
        admin.sql("insert into northstar.user_profiles (id) values (:id)")
                .param("id", id)
                .update();
        return id;
    }

    public UUID membership(UUID tenant, UUID user, String role, String status) {
        return admin.sql("""
                        insert into northstar.memberships (tenant_id, user_id, role, status)
                        values (:tenant, :user, :role, :status) returning id""")
                .param("tenant", tenant)
                .param("user", user)
                .param("role", role)
                .param("status", status)
                .query(UUID.class)
                .single();
    }

    /** A user with an active membership in a new tenant. */
    public Member member(String role) {
        UUID tenant = tenant();
        UUID user = user();
        UUID membership = membership(tenant, user, role, "active");
        return new Member(tenant, user, membership);
    }

    public record Member(UUID tenantId, UUID userId, UUID membershipId) {}

    /** A contact with a random E.164 phone number. */
    public UUID contact(UUID tenant) {
        return admin.sql("""
                        insert into northstar.contacts (tenant_id, normalized_phone)
                        values (:tenant, :phone) returning id""")
                .param("tenant", tenant)
                .param("phone", "+91" + (9_000_000_000L + (long) (Math.random() * 999_999_999L)))
                .query(UUID.class)
                .single();
    }

    /**
     * The smallest config format v1 accepts (workflow-spec.md section 15), as publishing stores it for a workflow's
     * version: the stages every config needs, with the workflow ID and version written in.
     */
    public static String minimalConfig(UUID workflow, int version) {
        return "{\"schema_version\": 1, \"workflow_id\": \"" + workflow + "\", \"version\": " + version
                + ", \"stages\": [{\"key\": \"new\", \"name\": \"New\"}, {\"key\": \"needs_human\"}]}";
    }

    /**
     * A workflow with one published version (published by the system), returning the version's ID. Written directly as
     * the table owner, as a fixture: the workflow service (step 3.1) is tested on its own.
     */
    public UUID workflowVersion(UUID tenant) {
        UUID workflow = admin.sql("""
                        insert into northstar.workflows (tenant_id, name, template)
                        values (:tenant, 'Shoot production', 'shoot_production') returning id""").param("tenant", tenant).query(UUID.class).single();
        UUID version = admin.sql("""
                        insert into northstar.workflow_versions (tenant_id, workflow_id, version, config)
                        values (:tenant, :workflow, 1, cast(:config as jsonb)) returning id""")
                .param("config", minimalConfig(workflow, 1))
                .param("tenant", tenant)
                .param("workflow", workflow)
                .query(UUID.class)
                .single();
        admin.sql("update northstar.workflows set current_version_id = :version where id = :workflow")
                .param("version", version)
                .param("workflow", workflow)
                .update();
        return version;
    }

    /**
     * A stored credential in the secrets schema (step 2.1a). The bytes are random, not a real ciphertext: the schema only
     * sees bytes and a key ID, and the cipher arrives in step 2.1b.
     */
    public UUID credential(UUID tenant) {
        byte[] notARealSecret = new byte[48];
        new java.security.SecureRandom().nextBytes(notARealSecret);
        return admin.sql("""
                        insert into secrets.integration_credentials (tenant_id, provider, encrypted_secret, key_id)
                        values (:tenant, 'whatsapp', :bytes, 'test-key') returning id""")
                .param("tenant", tenant)
                .param("bytes", notARealSecret)
                .query(UUID.class)
                .single();
    }

    /** A WhatsApp account with a random phone number ID, which is unique across tenants. */
    public UUID whatsAppAccount(UUID tenant) {
        return admin.sql("""
                        insert into northstar.whatsapp_accounts (tenant_id, waba_id, phone_number_id)
                        values (:tenant, :waba, :phone) returning id""")
                .param("tenant", tenant)
                .param("waba", "waba-" + UUID.randomUUID())
                .param("phone", "pn-" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    /** A WhatsApp account for the tenant, returning its random phone number ID: the key webhooks are routed by. */
    public String whatsAppNumber(UUID tenant) {
        String phoneNumberId = "pn-" + UUID.randomUUID();
        admin.sql("""
                        insert into northstar.whatsapp_accounts (tenant_id, waba_id, phone_number_id)
                        values (:tenant, :waba, :phone)""")
                .param("tenant", tenant)
                .param("waba", "waba-" + UUID.randomUUID())
                .param("phone", phoneNumberId)
                .update();
        return phoneNumberId;
    }

    /** A WhatsApp number of the tenant under this WABA (step 2.8a), returning its random phone number ID. */
    public String whatsAppNumber(UUID tenant, String wabaId) {
        String phoneNumberId = "pn-" + UUID.randomUUID();
        admin.sql("""
                        insert into northstar.whatsapp_accounts (tenant_id, waba_id, phone_number_id)
                        values (:tenant, :waba, :phone)""")
                .param("tenant", tenant)
                .param("waba", wabaId)
                .param("phone", phoneNumberId)
                .update();
        return phoneNumberId;
    }

    /**
     * The contact's WhatsApp conversation on a new number of the tenant, assigned to the membership (null: unassigned),
     * with an inbound message just now (step 2.3).
     */
    public UUID conversation(UUID tenant, UUID contact, UUID assignedMembership) {
        return admin.sql("""
                        insert into northstar.conversations
                          (tenant_id, contact_id, channel, whatsapp_phone_number_id, assigned_membership_id,
                           last_inbound_at)
                        values (:tenant, :contact, 'whatsapp', :number, :assigned, now()) returning id""")
                .param("tenant", tenant)
                .param("contact", contact)
                .param("number", whatsAppNumber(tenant))
                .param("assigned", assignedMembership)
                .query(UUID.class)
                .single();
    }

    /** An inbound text message in the conversation, with a random WhatsApp message ID (step 2.3). */
    public UUID message(UUID tenant, UUID conversation) {
        return admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type, body, sent_at)
                        values (:tenant, :conversation, 'in', 'contact', :wamid, 'text', 'Fixture message', now())
                        returning id""")
                .param("tenant", tenant)
                .param("conversation", conversation)
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    /** An approved template with a random name (step 2.3). */
    public UUID messageTemplate(UUID tenant) {
        return admin.sql("""
                        insert into northstar.message_templates (tenant_id, name, language, category, body, status)
                        values (:tenant, :name, 'en', 'UTILITY', 'Hello {{1}}', 'approved') returning id""")
                .param("tenant", tenant)
                .param("name", "fixture_" + UUID.randomUUID().toString().replace("-", ""))
                .query(UUID.class)
                .single();
    }

    /** A contact with this E.164 phone number and name (null: none). */
    public UUID contact(UUID tenant, String phone, String name) {
        return admin.sql("""
                        insert into northstar.contacts (tenant_id, normalized_phone, name)
                        values (:tenant, :phone, :name) returning id""")
                .param("tenant", tenant)
                .param("phone", phone)
                .param("name", name)
                .query(UUID.class)
                .single();
    }

    /**
     * The contact's WhatsApp conversation on this business number, assigned to the membership (null: unassigned), with no
     * inbound message yet.
     */
    public UUID conversation(UUID tenant, UUID contact, String phoneNumberId, UUID assignedMembership) {
        return admin.sql("""
                        insert into northstar.conversations
                          (tenant_id, contact_id, channel, whatsapp_phone_number_id, assigned_membership_id)
                        values (:tenant, :contact, 'whatsapp', :number, :assigned) returning id""")
                .param("tenant", tenant)
                .param("contact", contact)
                .param("number", phoneNumberId)
                .param("assigned", assignedMembership)
                .query(UUID.class)
                .single();
    }

    /**
     * An open lead in 'qualifying' for this contact and conversation (null: none linked, as a lead entered by hand),
     * assigned to the membership (null: unassigned).
     */
    public UUID lead(UUID tenant, UUID version, UUID contact, UUID conversation, UUID assignedMembership) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                           assigned_membership_id)
                        values (:tenant, :contact, :conversation, :version, 'qualifying', 'direct', :assigned)
                        returning id""")
                .param("tenant", tenant)
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", version)
                .param("assigned", assignedMembership)
                .query(UUID.class)
                .single();
    }

    /**
     * Moves the lead to a closing stage (lost, junk, completed or cancelled), which sets closed_at (W2), as the table
     * owner: a fixture, not a move (step 3.3 tests moves on their own). previous_stage is set only in Needs Human.
     */
    public void closeLead(UUID lead, String stage) {
        admin.sql("update northstar.leads set previous_stage = null, stage = :stage, closed_at = now() where id = :id")
                .param("stage", stage)
                .param("id", lead)
                .update();
    }

    /**
     * Sets the business's approval mode (step 3.7a, workflow-spec.md section 9) as the table owner, a fixture: true is
     * approval mode (a new business's), false automatic mode, in which a test whose subject is not approval sees its
     * actions run without waiting for review.
     */
    public void approvalMode(UUID tenant, boolean approvalMode) {
        admin.sql("update northstar.tenants set approval_mode = :mode where id = :id")
                .param("mode", approvalMode)
                .param("id", tenant)
                .update();
    }

    /** A workflow and one of its published versions. */
    public record Published(UUID workflowId, UUID versionId) {}

    /**
     * A workflow whose version 1 is this config (a document without workflow_id and version, which are written in as
     * publishing does), made current. Written directly as the table owner, as a fixture: a config the format refuses
     * (none, or another schema_version) can be stored this way, as versions from before step 3.1 were.
     */
    public Published workflow(UUID tenant, String config) {
        UUID workflow = admin.sql("""
                        insert into northstar.workflows (tenant_id, name, template)
                        values (:tenant, 'Shoot production', 'shoot_production') returning id""").param("tenant", tenant).query(UUID.class).single();
        return new Published(workflow, publish(tenant, workflow, 1, config));
    }

    /** Publishes this config as the workflow's version n and makes it current, returning the version's ID. */
    public UUID publish(UUID tenant, UUID workflow, int version, String config) {
        UUID id = admin.sql("""
                        insert into northstar.workflow_versions (tenant_id, workflow_id, version, config)
                        values (:tenant, :workflow, :version,
                                cast(:config as jsonb) || jsonb_build_object('workflow_id', cast(:workflow as text),
                                                                             'version', :version))
                        returning id""")
                .param("tenant", tenant)
                .param("workflow", workflow)
                .param("version", version)
                .param("config", config)
                .query(UUID.class)
                .single();
        admin.sql("update northstar.workflows set current_version_id = :version where id = :workflow")
                .param("version", id)
                .param("workflow", workflow)
                .update();
        return id;
    }

    /**
     * A lead for a new contact in this stage of the version, assigned to the membership (null: unassigned), as the
     * stage implies: closed in a closing stage, and in Needs Human entered from {@code previousStage}.
     */
    public UUID leadInStage(UUID tenant, UUID version, UUID assignedMembership, String stage, String previousStage) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, previous_stage, origin,
                           assigned_membership_id, closed_at)
                        values (:tenant, :contact, :version, :stage, :previous, 'direct', :assigned,
                                case when :stage in ('junk', 'lost', 'completed', 'cancelled') then now() end)
                        returning id""")
                .param("tenant", tenant)
                .param("contact", contact(tenant))
                .param("version", version)
                .param("stage", stage)
                .param("previous", previousStage)
                .param("assigned", assignedMembership)
                .query(UUID.class)
                .single();
    }

    /** An open lead for a new contact on the given version, assigned to the membership (null: unassigned). */
    public UUID lead(UUID tenant, UUID version, UUID assignedMembership) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, assigned_membership_id)
                        values (:tenant, :contact, :version, 'qualifying', 'direct', :assigned) returning id""")
                .param("tenant", tenant)
                .param("contact", contact(tenant))
                .param("version", version)
                .param("assigned", assignedMembership)
                .query(UUID.class)
                .single();
    }

    /**
     * A scheduled job for the lead with a crew of these members, one seat each in order (steps 6.1a and 6.1c). One
     * member's never overlap.
     */
    public UUID appointment(UUID tenant, UUID lead, Instant start, Instant end, UUID... crew) {
        UUID appointment = admin.sql("""
                        insert into northstar.appointments (tenant_id, lead_id, kind, starts_at, ends_at)
                        values (:tenant, :lead, 'job', :start, :end) returning id""")
                .param("tenant", tenant)
                .param("lead", lead)
                .param("start", start.atOffset(ZoneOffset.UTC))
                .param("end", end.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .single();
        for (int seat = 1; seat <= crew.length; seat++) {
            admin.sql("""
                            insert into northstar.appointment_members
                              (tenant_id, appointment_id, seat, membership_id, starts_at, ends_at, is_active)
                            values (:tenant, :appointment, :seat, :member, :start, :end, true)""")
                    .param("tenant", tenant)
                    .param("appointment", appointment)
                    .param("seat", seat)
                    .param("member", crew[seat - 1])
                    .param("start", start.atOffset(ZoneOffset.UTC))
                    .param("end", end.atOffset(ZoneOffset.UTC))
                    .update();
        }
        return appointment;
    }

    /** A hold on this time for the lead, for a day, with a seat for each of these members (step 6.1c). */
    public UUID slotHold(UUID tenant, UUID lead, Instant start, Instant end, UUID... crew) {
        UUID hold = admin.sql("""
                        insert into northstar.slot_holds (tenant_id, lead_id, starts_at, ends_at, expires_at)
                        values (:tenant, :lead, :start, :end, now() + interval '1 day') returning id""")
                .param("tenant", tenant)
                .param("lead", lead)
                .param("start", start.atOffset(ZoneOffset.UTC))
                .param("end", end.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .single();
        for (int seat = 1; seat <= crew.length; seat++) {
            admin.sql("""
                            insert into northstar.slot_hold_members
                              (tenant_id, slot_hold_id, seat, membership_id, starts_at, ends_at, is_held)
                            values (:tenant, :hold, :seat, :member, :start, :end, true)""")
                    .param("tenant", tenant)
                    .param("hold", hold)
                    .param("seat", seat)
                    .param("member", crew[seat - 1])
                    .param("start", start.atOffset(ZoneOffset.UTC))
                    .param("end", end.atOffset(ZoneOffset.UTC))
                    .update();
        }
        return hold;
    }
}
