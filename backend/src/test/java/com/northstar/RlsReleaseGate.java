package com.northstar;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The RLS release gate (data-model.md section 12): every rule a Northstar table, view or function must meet before it
 * can merge. {@link #violations} lists each broken rule as "schema.object: problem"; an empty list means the gate
 * passes.
 *
 * <p>Update the declarations in {@link #NORTHSTAR} in the same pull request as the migration that needs them.
 */
record RlsReleaseGate(
        List<String> schemas,
        Map<String, Set<String>> platformTables,
        Map<String, Set<String>> tenantTablePolicies,
        Set<String> insertOnlyTables,
        Map<String, Set<String>> lifecycleTables,
        Map<String, Set<String>> columnRestrictedUpdates,
        Set<String> securityDefinerFunctions,
        Map<String, String> isolatedSchemas,
        Set<String> adminReadSchemas) {

    static final RlsReleaseGate NORTHSTAR = new RlsReleaseGate(
            // Schemas the gate scans: Northstar's own, JobRunr's, tenant credentials and unrouted webhooks (step 2.1a).
            List.of("northstar", "jobrunr", "secrets", "ingest"),
            // Platform-wide tables with no tenant_id, each with its exact RLS policies (see policy(...) for the
            // format). An empty set means no policies: the app roles have no access. plans joins when created.
            // JobRunr's tables have no RLS; only jobrunr_user may use them (see isolatedSchemas below). Unrouted
            // webhooks have no tenant; only app_admin may read them (see adminReadSchemas below). The platform's
            // automation switch (step 3.8d): every app_user caller reads its one row; its history has no policy.
            Map.ofEntries(
                    Map.entry("northstar.flyway_schema_history", Set.of()),
                    Map.entry("ingest.unrouted_webhooks", Set.of()),
                    Map.entry("jobrunr.jobrunr_migrations", Set.of()),
                    Map.entry("jobrunr.jobrunr_jobs", Set.of()),
                    Map.entry("jobrunr.jobrunr_recurring_jobs", Set.of()),
                    Map.entry("jobrunr.jobrunr_backgroundjobservers", Set.of()),
                    Map.entry("jobrunr.jobrunr_metadata", Set.of()),
                    Map.entry(
                            "northstar.platform_automation",
                            Set.of(policy("platform_automation_read", "SELECT", "true", null))),
                    Map.entry("northstar.platform_automation_changes", Set.of()),
                    Map.entry(
                            "northstar.tenants",
                            Set.of(
                                    policy(
                                            "tenant_select",
                                            "SELECT",
                                            "(id = (current_setting('app.tenant_id'::text, true))::uuid)",
                                            null),
                                    policy(
                                            "tenant_insert",
                                            "INSERT",
                                            null,
                                            "(id = (current_setting('app.tenant_id'::text, true))::uuid)"),
                                    policy(
                                            "tenant_update",
                                            "UPDATE",
                                            "((id = (current_setting('app.tenant_id'::text, true))::uuid)"
                                                    + " AND (current_setting('app.role'::text, true) = 'admin'::text))",
                                            "((id = (current_setting('app.tenant_id'::text, true))::uuid)"
                                                    + " AND (current_setting('app.role'::text, true) = 'admin'::text))"))),
                    Map.entry(
                            "northstar.user_profiles",
                            Set.of(
                                    policy(
                                            "profile_select",
                                            "SELECT",
                                            "((id = (current_setting('app.user_id'::text, true))::uuid) OR (EXISTS ("
                                                    + " SELECT FROM northstar.memberships m WHERE ((m.user_id ="
                                                    + " user_profiles.id) AND (m.tenant_id ="
                                                    + " (current_setting('app.tenant_id'::text, true))::uuid)))))",
                                            null),
                                    policy(
                                            "profile_insert",
                                            "INSERT",
                                            null,
                                            "(id = (current_setting('app.user_id'::text, true))::uuid)"),
                                    policy(
                                            "profile_update",
                                            "UPDATE",
                                            "(id = (current_setting('app.user_id'::text, true))::uuid)",
                                            "(id = (current_setting('app.user_id'::text, true))::uuid)")))),
            // Policies on tenant tables besides tenant_isolation. Each must be restrictive and match exactly.
            Map.ofEntries(
                    Map.entry("northstar.memberships", adminOnlyWrites("memberships")),
                    Map.entry("northstar.invites", adminOnlyWrites("invites")),
                    Map.entry("northstar.leads", Set.of(staffSeeAssigned("leads"))),
                    Map.entry("northstar.conversations", Set.of(staffSeeAssigned("conversations"))),
                    Map.entry("northstar.messages", Set.of(staffSeeMessagesOfAssignedConversations())),
                    Map.entry("northstar.events", Set.of(staffSeeEventsOfAssignedLeads())),
                    // Step 3.5a: a lead's step runs follow their lead, as its events do.
                    Map.entry("northstar.step_runs", Set.of(staffSeeStepRunsOfAssignedLeads())),
                    // Step 3.6a: a lead's timers follow their lead, as its step runs do.
                    Map.entry("northstar.timers", Set.of(staffSeeTimersOfAssignedLeads())),
                    // Step 3.8a: an acknowledgement follows its lead, and a member acknowledges only as themselves.
                    Map.entry("northstar.attention_acknowledgements", acknowledgementPolicies()),
                    // Step 3.9b: a note follows its lead; a member writes one as its author, and deletes their own
                    // unless an admin.
                    Map.entry("northstar.notes", notePolicies()),
                    // Step 3.9b: a task follows its lead; a member opens one as its creator, staff only for themselves.
                    Map.entry("northstar.tasks", taskPolicies()),
                    // Step 3.3: a lead's timeline follows its lead, and a member writes rows only in their own name.
                    Map.entry("northstar.timeline_events", timelinePolicies()),
                    Map.entry("northstar.contacts", staffContactPolicies()),
                    Map.entry(
                            "northstar.contact_sources",
                            Set.of(staffSeeContactsOfTheirWork("contact_sources", "contact_id"))),
                    Map.entry("northstar.message_templates", adminOrSystemWrites("message_templates")),
                    Map.entry("northstar.request_keys", Set.of(staffSeeOwnRequestKeys())),
                    // Step 3.1: staff never edit workflows; a version is published by an admin as themselves, or by
                    // the system actor as nobody.
                    Map.entry("northstar.workflows", adminOrSystemWrites("workflows")),
                    Map.entry("northstar.workflow_versions", Set.of(publishVersionsAsYourself())),
                    // Step 3.11: a migration's answer is admins' and the system actor's only.
                    Map.entry(
                            "northstar.workflow_migrations",
                            Set.of(adminOrSystemOnly("workflow_migrations_admin_only"))),
                    // Step 4.4a: a lead's field values follow their lead; only the system actor writes the AI's, and
                    // only a member a member's.
                    Map.entry("northstar.lead_fields", leadFieldPolicies()),
                    // Step 4.6b: a lead's scores follow their lead; only the system actor writes one.
                    Map.entry("northstar.lead_score_history", leadScoreHistoryPolicies()),
                    // Step 4.5b: a voice note's or image's text follows its message's conversation; only the system
                    // actor writes one.
                    Map.entry("northstar.media_texts", mediaTextPolicies()),
                    // Step 4.2: the record of an AI turn's parts is admins' and the system actor's only.
                    Map.entry("northstar.ai_tool_calls", Set.of(adminOrSystemOnly("ai_tool_calls_admin_only"))),
                    // Step 4.3a: the business's FAQ is admins' and the system actor's only.
                    Map.entry("northstar.faq_entries", Set.of(adminOrSystemOnly("faq_entries_admin_only"))),
                    // Step 6.1b: staff read only their own skills and leave; admins write them, leave as themselves.
                    Map.entry("northstar.staff_skills", staffReadOwnAdminsWrite("staff_skills")),
                    Map.entry("northstar.staff_leave", staffLeavePolicies()),
                    // Steps 6.1a and 6.1c: staff see the appointments and holds of the crews they are in, through their
                    // own seats, and write none of them.
                    Map.entry(
                            "northstar.appointments",
                            crewPolicies(
                                    "appointments",
                                    staffSeeTheirCrews(
                                            "appointments",
                                            "appointment_members",
                                            "c.appointment_id = appointments.id",
                                            true))),
                    Map.entry(
                            "northstar.appointment_members",
                            crewPolicies("appointment_members", staffSeeOwnRows("appointment_members", true))),
                    Map.entry(
                            "northstar.slot_holds",
                            crewPolicies(
                                    "slot_holds",
                                    staffSeeTheirCrews(
                                            "slot_holds",
                                            "slot_hold_members",
                                            "c.slot_hold_id = slot_holds.id",
                                            false))),
                    Map.entry(
                            "northstar.slot_hold_members",
                            crewPolicies("slot_hold_members", staffSeeOwnRows("slot_hold_members", false))),
                    // Step 6.1a: staff see their own Google connection and busy times; only the system actor writes
                    // busy
                    // times.
                    Map.entry("northstar.calendar_connections", Set.of(staffSeeOwn("calendar_connections"))),
                    Map.entry("northstar.busy_blocks", busyBlockPolicies()),
                    // Step 6.2a: a connect attempt is its starter's alone, admins included; the business's is for
                    // admins; only the system actor deletes one.
                    Map.entry("northstar.google_connect_attempts", googleConnectAttemptPolicies()),
                    // Step 6.1a: an appointment's history follows it; an admin writes it as themselves, the system
                    // actor as nobody.
                    Map.entry("northstar.appointment_assignments", appointmentAssignmentPolicies())),
            // app_user may insert and read, never update or delete.
            Set.of(
                    "northstar.workflow_versions",
                    "northstar.timeline_events",
                    "northstar.audit_log",
                    "northstar.lead_score_history",
                    "northstar.credit_notes",
                    "northstar.contact_sources",
                    "northstar.request_keys",
                    "northstar.attention_acknowledgements",
                    // Step 3.11: a migration's final answer, stored once.
                    "northstar.workflow_migrations",
                    // Step 4.2: the record of an AI turn's parts, written once per attempt.
                    "northstar.ai_tool_calls",
                    // Step 4.4a: a lead's field values with their provenance, one row per value.
                    "northstar.lead_fields",
                    // Step 4.5b: what the AI read in a client's voice note or image, written once.
                    "northstar.media_texts",
                    // Step 6.1a: who an appointment was assigned to, one row per change.
                    "northstar.appointment_assignments",
                    // Step 6.1c: a held crew's seats, written once with the hold; only its state follows the hold's.
                    "northstar.slot_hold_members",
                    // Step 3.8d: written only by northstar.set_platform_automation; app_user has no privilege at all.
                    "northstar.platform_automation_changes"),
            // app_user may never delete or update the whole row; only the listed status and processing columns are
            // updatable. Each list is filled in by the migration that creates the table.
            Map.ofEntries(
                    Map.entry(
                            "northstar.actions",
                            Set.of(
                                    "status",
                                    "result",
                                    "attempts",
                                    "next_attempt_at",
                                    "lease_expires_at",
                                    "last_attempt_at",
                                    "last_error_class",
                                    "last_error_code",
                                    "approver_membership_id",
                                    "approved_at",
                                    // A decision on an action waiting for review (step 3.7b).
                                    "review_decision",
                                    // Set exactly when an action is cancelled (step 2.5); the recipient is written
                                    // once.
                                    "cancel_reason")),
                    Map.entry("northstar.webhook_events", Set.of("processed_at", "error")),
                    // The engine processes an event once, with its outcome and any failed attempts (step 3.4a);
                    // everything else is written once (step 2.4a).
                    Map.entry(
                            "northstar.events",
                            Set.of("processed_at", "outcome", "attempts", "error_code", "next_attempt_at")),
                    // A step's run is started or skipped once, and a started one ends once (step 3.5a).
                    Map.entry("northstar.step_runs", Set.of("status", "reason")),
                    // A timer moves on once in status, with its reason; quiet hours move its time and job (step 3.6a);
                    // the business's paused automation records when it held it, once (step 3.8c).
                    Map.entry(
                            "northstar.timers",
                            Set.of("status", "reason", "fire_at", "job_id", "fired_at", "held_since")),
                    // provider_message_id, media_path, delivered_at and read_at are set once (messages_set_once,
                    // NSM01), and so are media_mime_type and media_bytes (step 4.5a); status only moves forward
                    // (messages_status_forward, NSM02, step 2.7).
                    Map.entry(
                            "northstar.messages",
                            Set.of(
                                    "status",
                                    "error_code",
                                    "sent_at",
                                    "delivered_at",
                                    "read_at",
                                    "provider_message_id",
                                    "media_path",
                                    "media_mime_type",
                                    "media_bytes")),
                    Map.entry("northstar.payments", Set.of()),
                    Map.entry("northstar.invoices", Set.of()),
                    // Step 3.9b: a note's text is only cleared, once, when it is deleted (notes_tombstone_only, NSN01).
                    Map.entry("northstar.notes", Set.of("body", "deleted_at", "deleted_by_membership_id")),
                    // Step 3.9b: a task is done or cancelled once; a reassignment moves an open one (NST01).
                    Map.entry(
                            "northstar.tasks",
                            Set.of("owner_membership_id", "status", "completed_at", "cancel_reason")),
                    Map.entry("northstar.refunds", Set.of())),
            // Tables app_user may update only in these columns, and never delete from. The declaration must match the
            // column grants exactly, so a migration that widens one fails the build.
            Map.ofEntries(
                    Map.entry("northstar.memberships", Set.of("role", "status", "whatsapp_phone")),
                    Map.entry("northstar.invites", Set.of("revoked_at")),
                    Map.entry(
                            "northstar.tenants",
                            Set.of(
                                    "name",
                                    "industry",
                                    "timezone",
                                    "locale",
                                    "brand_tone",
                                    "legal_name",
                                    "gstin",
                                    "state_code",
                                    "billing_address",
                                    "approval_mode",
                                    "quiet_hours",
                                    // The business's automation switch (step 3.8c), set by an admin's pause and resume.
                                    "automation_paused_at",
                                    "automation_paused_by_membership_id",
                                    // Whether it replies in the client's language (step 4.5c), set by an admin.
                                    "reply_in_client_language",
                                    // Its working hours (step 6.1b), set by an admin.
                                    "working_hours")),
                    // Step 6.1b: a leave is written once and only ever cancelled.
                    Map.entry("northstar.staff_leave", Set.of("cancelled_at", "cancelled_by")),
                    Map.entry("northstar.user_profiles", Set.of("full_name", "phone", "avatar_path")),
                    // Step 3.8d: app_user only reads the platform's switch; northstar.set_platform_automation writes
                    // it.
                    Map.entry("northstar.platform_automation", Set.of()),
                    Map.entry(
                            "northstar.integrations",
                            Set.of(
                                    "status",
                                    "account_label",
                                    "scopes",
                                    "credential_id",
                                    "last_success_at",
                                    "last_error_code",
                                    "last_error_at")),
                    Map.entry(
                            "northstar.whatsapp_accounts",
                            Set.of(
                                    "display_phone",
                                    "display_name",
                                    "quality_rating",
                                    "messaging_limit",
                                    "verified_at")),
                    // window_expires_at is generated; the contact, channel and WhatsApp number never change.
                    // last_message_at (step 2.9a) is moved forward by every stored message.
                    Map.entry(
                            "northstar.conversations",
                            Set.of(
                                    "status",
                                    "automation_paused",
                                    "taken_over_by_membership_id",
                                    "taken_over_at",
                                    "needs_human",
                                    "assigned_membership_id",
                                    "last_inbound_at",
                                    "last_message_at",
                                    "last_contact_message_at")),
                    // Step 3.1: tenant, template and creation time are written once; a workflow is never deleted.
                    Map.entry("northstar.workflows", Set.of("name", "draft_config", "current_version_id")),
                    // A template's name and language are its identity.
                    Map.entry(
                            "northstar.message_templates",
                            Set.of(
                                    "body",
                                    "variables",
                                    "category",
                                    // Step 3.5b: a category Meta changed, flagged for the admin.
                                    "previous_category",
                                    "category_changed_at",
                                    "provider_template_id",
                                    "status",
                                    "approved_at",
                                    "meta_updated_at")),
                    // Step 4.3a: an entry is edited, deactivated and reactivated, never deleted.
                    Map.entry(
                            "northstar.faq_entries",
                            Set.of("question", "answer", "is_active", "updated_by_membership_id")),
                    // Step 6.1a: whose connection it is never changes; a disconnected one keeps its row.
                    Map.entry(
                            "northstar.calendar_connections",
                            Set.of(
                                    "google_calendar_id",
                                    "credential_id",
                                    "status",
                                    "last_synced_at",
                                    "last_error_code",
                                    "last_error_at")),
                    // Step 6.1a: another slot is another hold.
                    Map.entry("northstar.slot_holds", Set.of("payment_id", "expires_at", "status")),
                    // Step 6.1c: a seat is refilled, flagged or removed; its time moves only with the appointment's.
                    Map.entry(
                            "northstar.appointment_members",
                            Set.of("skill", "membership_id", "flagged_at", "flag_reason", "removed_at")),
                    // Step 6.1a: a reschedule moves the same row; its lead and kind never change.
                    Map.entry(
                            "northstar.appointments",
                            Set.of(
                                    "starts_at",
                                    "ends_at",
                                    "location",
                                    "status",
                                    "google_event_ids",
                                    "version",
                                    "cancelled_at"))),
            // SECURITY DEFINER functions, as "schema.name(argument types)". Each must also pin search_path and be
            // executable by app_user only, but set_platform_automation by app_admin only (its own test checks each).
            Set.of(
                    "northstar.current_membership()",
                    "northstar.slug_is_taken(candidate text)",
                    "northstar.accept_invite(p_token_hash text, p_email text)",
                    "northstar.tenants_with_due_actions()",
                    "northstar.tenants_with_unprocessed_webhooks(p_older_than interval)",
                    "northstar.tenants_with_unprocessed_events(p_older_than interval)",
                    "northstar.tenants_with_due_timers(p_older_than interval)",
                    // Step 6.2a: the Google connect attempts' sweep scan.
                    "northstar.tenants_with_google_connect_attempts_to_sweep()",
                    "northstar.set_invite_token(p_invite_id uuid, p_token_hash text)",
                    "northstar.whatsapp_tenants(p_phone_number_ids text[])",
                    "northstar.whatsapp_waba_tenants(p_waba_ids text[])",
                    "northstar.tenants_with_whatsapp()",
                    "northstar.park_invalid_signature(p_provider text, p_body_bytes integer)",
                    "northstar.contact_for_new_lead(p_phone text)",
                    "northstar.lead_contact_is_repeat_customer(p_lead_id uuid)",
                    // Step 3.10: a trigger function, executable by no role (a trigger needs no grant to fire).
                    "northstar.mark_returning_lead()",
                    "northstar.park_unknown_account(p_provider text, p_provider_event_id text, p_routing_key text,"
                            + " p_body_bytes integer, p_payload jsonb)",
                    // Step 3.8d: the one function only app_admin executes (PlatformAutomationTests).
                    "northstar.set_platform_automation(p_paused boolean, p_operator text, p_reason text)"),
            // Schemas that belong to one login role: no other app or browser role may use the schema or anything in
            // it, and that role may use no other scanned schema. A tenant table in one has its tenant_isolation policy
            // for that role instead of app_user.
            Map.of("jobrunr", "jobrunr_user", "secrets", "secrets_user"),
            // Schemas only app_admin may read: it has usage and select, nothing more, and every other app or browser
            // role has nothing at all (writes go through allowlisted SECURITY DEFINER functions).
            Set.of("ingest"));

    /** Every role that must stay out of a schema it does not own (see isolatedSchemas and adminReadSchemas). */
    private static final List<String> APP_AND_BROWSER_ROLES =
            List.of("app_user", "app_admin", "jobrunr_user", "secrets_user", "anon", "authenticated", "public");

    /** The tenant_isolation expression exactly as Postgres stores it for the policy in data-model.md section 12. */
    static final String TENANT_ISOLATION_EXPRESSION =
            "(tenant_id = (current_setting('app.tenant_id'::text, true))::uuid)";

    /**
     * A permissive app_user policy as the gate compares it: name, command, and the using and with check expressions
     * exactly as Postgres stores them (null when absent), with whitespace collapsed.
     */
    static String policy(String name, String command, String using, String withCheck) {
        return describe(name, "PERMISSIVE", command, "{app_user}", using, withCheck);
    }

    /** A restrictive app_user policy, in the same format as {@link #policy}. */
    static String restrictivePolicy(String name, String command, String using, String withCheck) {
        return describe(name, "RESTRICTIVE", command, "{app_user}", using, withCheck);
    }

    // The staff policies (P11), as Postgres stores them. Admins and the system actor pass on the role alone; staff only
    // through their own active membership. The same expression guards reads and writes.
    private static final String ADMIN_OR_SYSTEM =
            "(current_setting('app.role'::text, true) = ANY (ARRAY['admin'::text, 'system'::text]))";
    private static final String STAFF = "(current_setting('app.role'::text, true) = 'staff'::text)";
    private static final String MY_ACTIVE_MEMBERSHIP =
            "( SELECT m.id FROM northstar.memberships m WHERE ((m.tenant_id ="
                    + " (current_setting('app.tenant_id'::text, true))::uuid) AND (m.user_id ="
                    + " (NULLIF(current_setting('app.user_id'::text, true), ''::text))::uuid) AND (m.status ="
                    + " 'active'::text)))";

    /**
     * The restrictive policy on a table with its own assigned_membership_id (leads since step 1.13, conversations since
     * step 2.3): staff see only the rows assigned to their own active membership.
     */
    private static String staffSeeAssigned(String table) {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (assigned_membership_id = "
                + MY_ACTIVE_MEMBERSHIP + ")))";
        return restrictivePolicy(table + "_staff_assigned", "ALL", assigned, assigned);
    }

    /** The restrictive policy on messages (step 2.3): staff see only the messages of their assigned conversations. */
    private static String staffSeeMessagesOfAssignedConversations() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM"
                + " northstar.conversations c WHERE ((c.tenant_id = messages.tenant_id) AND (c.id ="
                + " messages.conversation_id) AND (c.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        return restrictivePolicy("messages_staff_assigned", "ALL", assigned, assigned);
    }

    /**
     * The restrictive policy on events (step 2.4a): staff see only the events of leads assigned to them; an event with
     * no lead is for admins and the system actor only.
     */
    private static String staffSeeEventsOfAssignedLeads() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = events.tenant_id) AND (l.id = events.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        return restrictivePolicy("events_staff_assigned", "ALL", assigned, assigned);
    }

    /** The restrictive policy on step_runs (step 3.5a): staff see only the runs of leads assigned to them. */
    private static String staffSeeStepRunsOfAssignedLeads() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = step_runs.tenant_id) AND (l.id = step_runs.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        return restrictivePolicy("step_runs_staff_assigned", "ALL", assigned, assigned);
    }

    /** The restrictive policy on timers (step 3.6a): staff see only the timers of leads assigned to them. */
    private static String staffSeeTimersOfAssignedLeads() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = timers.tenant_id) AND (l.id = timers.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        return restrictivePolicy("timers_staff_assigned", "ALL", assigned, assigned);
    }

    /**
     * The restrictive policies on attention_acknowledgements (step 3.8a): staff see and write only the rows of leads
     * assigned to them (a lead-less row is for admins and the system actor), and an admin or a staff member inserts one
     * only in their own name.
     */
    private static Set<String> acknowledgementPolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = attention_acknowledgements.tenant_id) AND (l.id ="
                + " attention_acknowledgements.lead_id) AND (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP
                + "))))))";
        String own = "((current_setting('app.role'::text, true) = ANY (ARRAY['admin'::text, 'staff'::text])) AND"
                + " (membership_id = " + MY_ACTIVE_MEMBERSHIP + "))";
        return Set.of(
                restrictivePolicy("attention_acknowledgements_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("attention_acknowledgements_member_own", "INSERT", null, own));
    }

    /**
     * The restrictive policies on timeline_events (step 3.3): staff see and write only the rows of leads assigned to
     * them; the system actor records any actor, an admin or a staff member only themselves.
     */
    private static Set<String> timelinePolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = timeline_events.tenant_id) AND (l.id = timeline_events.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String ownActor =
                "((current_setting('app.role'::text, true) = 'system'::text) OR ((current_setting('app.role'::text,"
                        + " true) = ANY (ARRAY['admin'::text, 'staff'::text])) AND (actor_type = 'staff'::text) AND"
                        + " (actor_membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))";
        return Set.of(
                restrictivePolicy("timeline_events_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("timeline_events_actor_own", "INSERT", null, ownActor));
    }

    /**
     * The restrictive policies on notes (step 3.9b): staff see and write only the notes of leads assigned to them; an
     * admin or a staff member writes a note only as its author; an admin updates any note, a staff member only their own,
     * and the deleter recorded is always the caller.
     */
    private static Set<String> notePolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = notes.tenant_id) AND (l.id = notes.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String ownAuthor = "((current_setting('app.role'::text, true) = ANY (ARRAY['admin'::text, 'staff'::text])) AND"
                + " (author_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))";
        String authorOrAdmin = "((current_setting('app.role'::text, true) = 'admin'::text) OR (" + STAFF
                + " AND (author_membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))";
        String deleterIsMe = "(deleted_by_membership_id = " + MY_ACTIVE_MEMBERSHIP + ")";
        return Set.of(
                restrictivePolicy("notes_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("notes_member_own", "INSERT", null, ownAuthor),
                restrictivePolicy("notes_author_or_admin_update", "UPDATE", authorOrAdmin, deleterIsMe));
    }

    /**
     * The restrictive policies on lead_fields (step 4.4a): staff see and write only the fields of leads assigned to them;
     * the system actor writes the AI's values, and an admin or a staff member a member's.
     */
    private static Set<String> leadFieldPolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = lead_fields.tenant_id) AND (l.id = lead_fields.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String setByOwn = "(((set_by = 'ai'::text) AND (current_setting('app.role'::text, true) = 'system'::text)) OR"
                + " ((set_by = 'staff'::text) AND (current_setting('app.role'::text, true) = ANY"
                + " (ARRAY['admin'::text, 'staff'::text]))))";
        return Set.of(
                restrictivePolicy("lead_fields_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("lead_fields_set_by_own", "INSERT", null, setByOwn));
    }

    /**
     * The restrictive policies on lead_score_history (step 4.6b): staff see only the scores of leads assigned to them;
     * only the system actor writes one.
     */
    private static Set<String> leadScoreHistoryPolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = lead_score_history.tenant_id) AND (l.id = lead_score_history.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String systemOnly = "(current_setting('app.role'::text, true) = 'system'::text)";
        return Set.of(
                restrictivePolicy("lead_score_history_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("lead_score_history_system_only", "INSERT", null, systemOnly));
    }

    /**
     * The restrictive policies on media_texts (step 4.5b): staff see only the texts of messages in conversations
     * assigned to them; only the system actor writes one.
     */
    private static Set<String> mediaTextPolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM (northstar.messages msg"
                + " JOIN northstar.conversations c ON (((c.tenant_id = msg.tenant_id) AND (c.id = msg.conversation_id))))"
                + " WHERE ((msg.tenant_id = media_texts.tenant_id) AND (msg.id = media_texts.message_id) AND"
                + " (c.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String systemOnly = "(current_setting('app.role'::text, true) = 'system'::text)";
        return Set.of(
                restrictivePolicy("media_texts_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("media_texts_system_only", "INSERT", null, systemOnly));
    }

    /**
     * The restrictive policies on tasks (step 3.9b): staff see and write only the tasks of leads assigned to them, and
     * since step 3.9c never an unowned one; the system actor opens any task, an admin only as its creator, a staff
     * member only as its creator and its owner.
     */
    private static Set<String> taskPolicies() {
        String assigned = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (owner_membership_id IS NOT NULL)"
                + " AND (EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = tasks.tenant_id) AND (l.id = tasks.lead_id) AND"
                + " (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + "))))))";
        String own = "((current_setting('app.role'::text, true) = 'system'::text) OR"
                + " ((current_setting('app.role'::text, true) = 'admin'::text) AND (created_by_membership_id = "
                + MY_ACTIVE_MEMBERSHIP + ")) OR (" + STAFF + " AND (created_by_membership_id = "
                + MY_ACTIVE_MEMBERSHIP + ") AND (owner_membership_id = created_by_membership_id)))";
        return Set.of(
                restrictivePolicy("tasks_staff_assigned", "ALL", assigned, assigned),
                restrictivePolicy("tasks_member_own", "INSERT", null, own));
    }

    /**
     * Staff see a contact and its sources while one of its leads, open or closed, or its conversation is assigned to
     * them (step 2.3). contactId is the table's column naming the contact.
     */
    private static String contactOfTheirWork(String table, String contactId) {
        return "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND ((EXISTS ( SELECT FROM northstar.leads l"
                + " WHERE ((l.tenant_id = " + table + ".tenant_id) AND (l.contact_id = " + table + "." + contactId
                + ") AND (l.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))) OR (EXISTS ( SELECT FROM"
                + " northstar.conversations c WHERE ((c.tenant_id = " + table + ".tenant_id) AND (c.contact_id = "
                + table + "." + contactId + ") AND (c.assigned_membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))))))";
    }

    /** The restrictive policy on contact_sources (step 2.3): the same expression guards reads and writes. */
    private static String staffSeeContactsOfTheirWork(String table, String contactId) {
        String assigned = contactOfTheirWork(table, contactId);
        return restrictivePolicy(table + "_staff_assigned", "ALL", assigned, assigned);
    }

    /**
     * The restrictive policies on contacts (step 2.10, split from step 2.3's one): select, update and delete keep the
     * step 2.3 expression; insert is open to staff with an active membership, so manual lead entry can add a contact
     * before its lead exists. An insert never makes a row visible, so reads are unchanged.
     */
    private static Set<String> staffContactPolicies() {
        String assigned = contactOfTheirWork("contacts", "id");
        String activeStaffMember = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM"
                + " northstar.memberships m WHERE ((m.tenant_id = (current_setting('app.tenant_id'::text,"
                + " true))::uuid) AND (m.user_id = (NULLIF(current_setting('app.user_id'::text, true),"
                + " ''::text))::uuid) AND (m.status = 'active'::text))))))";
        return Set.of(
                restrictivePolicy("contacts_staff_assigned_select", "SELECT", assigned, null),
                restrictivePolicy("contacts_staff_assigned_update", "UPDATE", assigned, assigned),
                restrictivePolicy("contacts_staff_assigned_delete", "DELETE", assigned, null),
                restrictivePolicy("contacts_staff_insert", "INSERT", null, activeStaffMember));
    }

    /** The restrictive policy on request_keys (step 2.10): staff see and write only their own keys. */
    private static String staffSeeOwnRequestKeys() {
        return staffSeeOwn("request_keys");
    }

    /** The restrictive policy on a table with its own membership_id: staff see and write only their own rows. */
    private static String staffSeeOwn(String table) {
        String own = "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))";
        return restrictivePolicy(table + "_staff_own", "ALL", own, own);
    }

    /** The restrictive policies on busy_blocks (step 6.1a): staff see only their own; only the system actor writes. */
    private static Set<String> busyBlockPolicies() {
        String systemOnly = "(current_setting('app.role'::text, true) = 'system'::text)";
        return Set.of(
                staffSeeOwn("busy_blocks"),
                restrictivePolicy("busy_blocks_system_insert", "INSERT", null, systemOnly),
                restrictivePolicy("busy_blocks_system_delete", "DELETE", systemOnly, null));
    }

    /**
     * The restrictive policies on google_connect_attempts (step 6.2a): a member, admin or staff, sees and writes only the
     * attempts they started, and the system actor all (P11); the business's are for admins; only the system actor
     * deletes.
     */
    private static Set<String> googleConnectAttemptPolicies() {
        String systemOnly = "(current_setting('app.role'::text, true) = 'system'::text)";
        String starter = "(" + systemOnly + " OR ((current_setting('app.role'::text, true) = ANY (ARRAY['admin'::text,"
                + " 'staff'::text])) AND (membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))";
        String businessAdmin = "((target_membership_id IS NOT NULL) OR " + ADMIN_OR_SYSTEM + ")";
        return Set.of(
                restrictivePolicy("google_connect_attempts_starter_own", "ALL", starter, starter),
                restrictivePolicy("google_connect_attempts_business_admin", "ALL", businessAdmin, businessAdmin),
                restrictivePolicy("google_connect_attempts_system_delete", "DELETE", systemOnly, null));
    }

    /**
     * The restrictive select policy on a member's own rows (crew seats since step 6.1c, skills and leave since step 6.1b):
     * staff see only their own, and where a row can be removed, not one that was.
     */
    private static String staffSeeOwnRows(String table, boolean removable) {
        return restrictivePolicy(
                table + "_staff_own",
                "SELECT",
                "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + (removable ? " AND (removed_at IS NULL)" : "")
                        + " AND (membership_id = " + MY_ACTIVE_MEMBERSHIP + ")))",
                null);
    }

    /** The restrictive policy on what a crew works on (step 6.1c): staff see it only while they have a seat in it. */
    private static String staffSeeTheirCrews(String table, String seats, String seatOfRow, boolean removable) {
        return restrictivePolicy(
                table + "_staff_crew",
                "SELECT",
                "(" + ADMIN_OR_SYSTEM + " OR (" + STAFF + " AND (EXISTS ( SELECT FROM northstar." + seats
                        + " c WHERE ((c.tenant_id = " + table + ".tenant_id) AND (" + seatOfRow + ")"
                        + (removable ? " AND (c.removed_at IS NULL)" : "") + " AND (c.membership_id = "
                        + MY_ACTIVE_MEMBERSHIP + "))))))",
                null);
    }

    /** Step 6.1b: staff read only their own rows; only admins write them. */
    private static Set<String> staffReadOwnAdminsWrite(String table) {
        Set<String> policies = new TreeSet<>(adminOnlyWrites(table));
        policies.add(staffSeeOwnRows(table, false));
        return policies;
    }

    /** Step 6.1b: {@link #staffReadOwnAdminsWrite}, and an admin adds and cancels leave as themselves, once. */
    private static Set<String> staffLeavePolicies() {
        Set<String> policies = new TreeSet<>(staffReadOwnAdminsWrite("staff_leave"));
        policies.add(restrictivePolicy(
                "staff_leave_created_by_own", "INSERT", null, "(created_by = " + MY_ACTIVE_MEMBERSHIP + ")"));
        policies.add(restrictivePolicy(
                "staff_leave_cancelled_by_own",
                "UPDATE",
                "(cancelled_at IS NULL)",
                "(cancelled_by = " + MY_ACTIVE_MEMBERSHIP + ")"));
        return policies;
    }

    /** Who sees a schedule's rows, and that only admins and the system actor write them (step 6.1c). */
    private static Set<String> crewPolicies(String table, String seen) {
        Set<String> policies = new TreeSet<>(adminOrSystemWrites(table));
        policies.add(seen);
        return policies;
    }

    /**
     * The restrictive policies on appointment_assignments (steps 6.1a and 6.1c): staff see only the history of
     * appointments they are in the crew of; the system actor writes as nobody, an admin as their own active membership.
     */
    private static Set<String> appointmentAssignmentPolicies() {
        String changedByOwn = "(((current_setting('app.role'::text, true) = 'system'::text) AND (changed_by IS NULL))"
                + " OR ((current_setting('app.role'::text, true) = 'admin'::text) AND (changed_by = "
                + MY_ACTIVE_MEMBERSHIP + ")))";
        return Set.of(
                staffSeeTheirCrews(
                        "appointment_assignments",
                        "appointment_members",
                        "c.appointment_id = appointment_assignments.appointment_id",
                        true),
                restrictivePolicy("appointment_assignments_changed_by_own", "INSERT", null, changedByOwn));
    }

    /**
     * Step 3.1: only the system actor (as nobody) or an admin (as their own active membership) inserts a published
     * workflow version.
     */
    private static String publishVersionsAsYourself() {
        String check = "(((current_setting('app.role'::text, true) = 'system'::text) AND (published_by IS NULL))"
                + " OR ((current_setting('app.role'::text, true) = 'admin'::text) AND (published_by = "
                + MY_ACTIVE_MEMBERSHIP + ")))";
        return restrictivePolicy("workflow_versions_publish_insert", "INSERT", null, check);
    }

    /** The restrictive policies that limit insert, update and delete to admins and the system actor (step 2.3). */
    private static Set<String> adminOrSystemWrites(String table) {
        return Set.of(
                restrictivePolicy(table + "_write_insert", "INSERT", null, ADMIN_OR_SYSTEM),
                restrictivePolicy(table + "_write_update", "UPDATE", ADMIN_OR_SYSTEM, ADMIN_OR_SYSTEM),
                restrictivePolicy(table + "_write_delete", "DELETE", ADMIN_OR_SYSTEM, null));
    }

    /** A restrictive policy that limits every command, reads included, to admins and the system actor (step 3.11). */
    private static String adminOrSystemOnly(String name) {
        return restrictivePolicy(name, "ALL", ADMIN_OR_SYSTEM, ADMIN_OR_SYSTEM);
    }

    /** The restrictive policies that limit insert, update and delete to app.role = 'admin'. */
    private static Set<String> adminOnlyWrites(String table) {
        String admin = "(current_setting('app.role'::text, true) = 'admin'::text)";
        return Set.of(
                restrictivePolicy(table + "_admin_insert", "INSERT", null, admin),
                restrictivePolicy(table + "_admin_update", "UPDATE", admin, admin),
                restrictivePolicy(table + "_admin_delete", "DELETE", admin, null));
    }

    List<String> violations(JdbcClient jdbc) {
        Set<String> violations = new TreeSet<>();
        checkTenantTables(jdbc, violations);
        checkTablesWithoutTenantId(jdbc, violations);
        checkTenantForeignKeys(jdbc, violations);
        checkViews(jdbc, violations);
        checkInsertOnlyTables(jdbc, violations);
        checkLifecycleTables(jdbc, violations);
        checkColumnRestrictedTables(jdbc, violations);
        checkSecurityDefinerFunctions(jdbc, violations);
        checkIsolatedSchemas(jdbc, violations);
        checkAdminReadSchemas(jdbc, violations);
        return new ArrayList<>(violations);
    }

    private void checkTenantTables(JdbcClient jdbc, Set<String> violations) {
        jdbc.sql("""
                        select n.nspname || '.' || c.relname as name, c.relrowsecurity, c.relforcerowsecurity,
                               a.attnotnull, a.atttypid = 'uuid'::regtype as is_uuid
                        from pg_class c
                        join pg_namespace n on n.oid = c.relnamespace
                        join pg_attribute a on a.attrelid = c.oid and a.attname = 'tenant_id' and not a.attisdropped
                        where n.nspname = any(string_to_array(:schemas, ',')) and c.relkind in ('r', 'p')""")
                .param("schemas", String.join(",", schemas))
                .query((rs, row) -> {
                    String table = rs.getString("name");
                    if (!rs.getBoolean("is_uuid")) violations.add(table + ": tenant_id is not uuid");
                    if (!rs.getBoolean("attnotnull")) violations.add(table + ": tenant_id is nullable");
                    if (!rs.getBoolean("relrowsecurity")) violations.add(table + ": RLS not enabled");
                    if (!rs.getBoolean("relforcerowsecurity")) violations.add(table + ": RLS not forced");
                    return table;
                })
                .list()
                .forEach(table -> checkTenantPolicies(jdbc, table, violations));
    }

    private void checkTenantPolicies(JdbcClient jdbc, String table, Set<String> violations) {
        Set<String> declared = tenantTablePolicies.getOrDefault(table, Set.of());
        Set<String> found = new TreeSet<>();
        boolean tenantIsolationFound = false;
        String tenantRole = tenantRole(table);
        for (Map<String, Object> policy : policies(jdbc, table)) {
            if ("tenant_isolation".equals(policy.get("policyname"))) {
                tenantIsolationFound = true;
                boolean exact = "PERMISSIVE".equals(policy.get("permissive"))
                        && "ALL".equals(policy.get("cmd"))
                        && ("{" + tenantRole + "}").equals(policy.get("roles"))
                        && TENANT_ISOLATION_EXPRESSION.equals(policy.get("qual"))
                        && TENANT_ISOLATION_EXPRESSION.equals(policy.get("with_check"));
                if (!exact) violations.add(table + ": tenant_isolation policy differs from data-model.md section 12");
            } else if ("PERMISSIVE".equals(policy.get("permissive"))) {
                violations.add(table + ": policy " + policy.get("policyname") + " is permissive, must be restrictive");
            } else {
                String actual = describe(policy);
                found.add(actual);
                if (!declared.contains(actual)) violations.add(table + ": undeclared or changed policy: " + actual);
            }
        }
        if (!tenantIsolationFound) violations.add(table + ": tenant_isolation policy missing");
        for (String policy : declared) {
            if (!found.contains(policy)) violations.add(table + ": declared policy missing: " + policy);
        }
    }

    /** The role a tenant table's tenant_isolation policy is for: its isolated schema's role, or app_user. */
    String tenantRole(String table) {
        return isolatedSchemas.getOrDefault(table.substring(0, table.indexOf('.')), "app_user");
    }

    private void checkTablesWithoutTenantId(JdbcClient jdbc, Set<String> violations) {
        jdbc
                .sql("""
                        select n.nspname || '.' || c.relname as name, c.relrowsecurity, c.relforcerowsecurity
                        from pg_class c
                        join pg_namespace n on n.oid = c.relnamespace
                        where n.nspname = any(string_to_array(:schemas, ',')) and c.relkind in ('r', 'p')
                          and not exists (select from pg_attribute a
                                          where a.attrelid = c.oid and a.attname = 'tenant_id' and not a.attisdropped)""")
                .param("schemas", String.join(",", schemas))
                .query((rs, row) -> {
                    String table = rs.getString("name");
                    Set<String> declaredPolicies = platformTables.get(table);
                    if (declaredPolicies == null) {
                        violations.add(table + ": no tenant_id and not declared platform-wide");
                    } else if (!declaredPolicies.isEmpty()) {
                        if (!rs.getBoolean("relrowsecurity")) violations.add(table + ": RLS not enabled");
                        if (!rs.getBoolean("relforcerowsecurity")) violations.add(table + ": RLS not forced");
                    }
                    return table;
                })
                .list()
                .stream()
                .filter(platformTables::containsKey)
                .forEach(table -> checkPlatformPolicies(jdbc, table, violations));
    }

    private void checkPlatformPolicies(JdbcClient jdbc, String table, Set<String> violations) {
        Set<String> declared = platformTables.get(table);
        Set<String> actual = new TreeSet<>();
        for (Map<String, Object> policy : policies(jdbc, table)) {
            actual.add(describe(policy));
        }
        for (String policy : actual) {
            if (!declared.contains(policy)) violations.add(table + ": undeclared or changed policy: " + policy);
        }
        for (String policy : declared) {
            if (!actual.contains(policy)) violations.add(table + ": declared policy missing: " + policy);
        }
    }

    /** A foreign key between two tables that both carry tenant_id must pair tenant_id with tenant_id. */
    private void checkTenantForeignKeys(JdbcClient jdbc, Set<String> violations) {
        jdbc.sql("""
                        select n.nspname || '.' || c.relname || ': foreign key ' || con.conname || ' to '
                               || pn.nspname || '.' || pc.relname || ' does not include tenant_id'
                        from pg_constraint con
                        join pg_class c on c.oid = con.conrelid
                        join pg_namespace n on n.oid = c.relnamespace
                        join pg_class pc on pc.oid = con.confrelid
                        join pg_namespace pn on pn.oid = pc.relnamespace
                        where con.contype = 'f' and n.nspname = any(string_to_array(:schemas, ','))
                          and exists (select from pg_attribute
                                      where attrelid = con.conrelid and attname = 'tenant_id' and not attisdropped)
                          and exists (select from pg_attribute
                                      where attrelid = con.confrelid and attname = 'tenant_id' and not attisdropped)
                          and not exists (
                                select from unnest(con.conkey, con.confkey) as k(child_attnum, parent_attnum)
                                join pg_attribute ca on ca.attrelid = con.conrelid and ca.attnum = k.child_attnum
                                join pg_attribute pa on pa.attrelid = con.confrelid and pa.attnum = k.parent_attnum
                                where ca.attname = 'tenant_id' and pa.attname = 'tenant_id')""")
                .param("schemas", String.join(",", schemas))
                .query(String.class)
                .list()
                .forEach(violations::add);
    }

    private void checkViews(JdbcClient jdbc, Set<String> violations) {
        jdbc.sql("""
                        select n.nspname || '.' || c.relname as name, c.relkind = 'm' as materialized,
                               coalesce('security_invoker=true' = any(c.reloptions), false) as invoker
                        from pg_class c
                        join pg_namespace n on n.oid = c.relnamespace
                        where n.nspname = any(string_to_array(:schemas, ',')) and c.relkind in ('v', 'm')""")
                .param("schemas", String.join(",", schemas))
                .query((rs, row) -> {
                    String view = rs.getString("name");
                    if (rs.getBoolean("materialized")) {
                        violations.add(view + ": materialized view bypasses RLS");
                    } else if (!rs.getBoolean("invoker")) {
                        violations.add(view + ": view without security_invoker bypasses RLS");
                    }
                    return view;
                })
                .list();
    }

    private void checkInsertOnlyTables(JdbcClient jdbc, Set<String> violations) {
        for (String table : insertOnlyTables) {
            for (String privilege : appUserPrivileges(jdbc, table)) {
                violations.add(table + ": insert-only but app_user has " + privilege);
            }
        }
    }

    private void checkLifecycleTables(JdbcClient jdbc, Set<String> violations) {
        lifecycleTables.forEach(
                (table, declared) -> checkUpdatableColumns(jdbc, table, declared, "lifecycle", false, violations));
    }

    private void checkColumnRestrictedTables(JdbcClient jdbc, Set<String> violations) {
        columnRestrictedUpdates.forEach((table, declared) ->
                checkUpdatableColumns(jdbc, table, declared, "column-restricted", true, violations));
    }

    /**
     * No delete, truncate or table-level update for app_user, and no updatable column outside the declaration. With
     * exact, every declared column must also be updatable, so the declaration and the grants cannot drift apart.
     */
    private static void checkUpdatableColumns(
            JdbcClient jdbc, String table, Set<String> declared, String tier, boolean exact, Set<String> violations) {
        if (!exists(jdbc, table)) return;
        for (String privilege : appUserPrivileges(jdbc, table)) {
            if (!privilege.equals("UPDATE on a column")) {
                violations.add(table + ": " + tier + " table but app_user has " + privilege);
            }
        }
        List<String> updatable =
                jdbc.sql("""
                        select attname from pg_attribute
                        where attrelid = cast(:table as regclass) and attnum > 0 and not attisdropped
                          and has_column_privilege('app_user', attrelid, attname, 'UPDATE')""").param("table", table).query(String.class).list();
        updatable.stream()
                .filter(column -> !declared.contains(column))
                .forEach(column -> violations.add(table + ": column " + column + " is updatable but not declared"));
        if (exact) {
            declared.stream()
                    .filter(column -> !updatable.contains(column))
                    .forEach(column -> violations.add(table + ": declared column " + column + " is not updatable"));
        }
    }

    /** app_user's write privileges beyond insert: table-level UPDATE, DELETE, TRUNCATE, and column-level UPDATE. */
    private static List<String> appUserPrivileges(JdbcClient jdbc, String table) {
        if (!exists(jdbc, table)) return List.of();
        return jdbc.sql("""
                        select p from unnest(array['UPDATE', 'DELETE', 'TRUNCATE']) p
                        where has_table_privilege('app_user', cast(:table as regclass), p)
                        union all
                        select 'UPDATE on a column'
                        where not has_table_privilege('app_user', cast(:table as regclass), 'UPDATE')
                          and has_any_column_privilege('app_user', cast(:table as regclass), 'UPDATE')""").param("table", table).query(String.class).list();
    }

    /**
     * SECURITY DEFINER functions run with their owner's rights (migrator bypasses RLS), so each must be allowlisted,
     * pin its search_path, and be executable by no browser-facing role.
     */
    private void checkSecurityDefinerFunctions(JdbcClient jdbc, Set<String> violations) {
        jdbc.sql("""
                        select n.nspname || '.' || p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')'
                                   as name,
                               exists (select from unnest(coalesce(p.proconfig, '{}')) c where c like 'search_path=%')
                                   as pins_search_path,
                               has_function_privilege('public', p.oid, 'EXECUTE')
                                   or has_function_privilege('anon', p.oid, 'EXECUTE')
                                   or has_function_privilege('authenticated', p.oid, 'EXECUTE') as browser_can_execute
                        from pg_proc p
                        join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = any(string_to_array(:schemas, ',')) and p.prosecdef""")
                .param("schemas", String.join(",", schemas))
                .query((rs, row) -> {
                    String function = rs.getString("name");
                    if (!securityDefinerFunctions.contains(function)) {
                        violations.add(function + ": SECURITY DEFINER function not on the allowlist");
                    }
                    if (!rs.getBoolean("pins_search_path")) {
                        violations.add(function + ": SECURITY DEFINER function does not pin search_path");
                    }
                    if (rs.getBoolean("browser_can_execute")) {
                        violations.add(function + ": SECURITY DEFINER function is executable by public, anon or"
                                + " authenticated");
                    }
                    return function;
                })
                .list();
    }

    /**
     * An isolated schema is used only by its role: every other app or browser role has no privilege on the schema or
     * on any table or view in it, and the role has none on the other scanned schemas or anything in them.
     */
    private void checkIsolatedSchemas(JdbcClient jdbc, Set<String> violations) {
        isolatedSchemas.forEach((schema, owner) -> {
            for (String role : APP_AND_BROWSER_ROLES) {
                if (!role.equals(owner)) checkNoAccess(jdbc, role, schema, violations);
            }
            for (String other : schemas) {
                if (!other.equals(schema)) checkNoAccess(jdbc, owner, other, violations);
            }
        });
    }

    /**
     * An admin-read schema is read only by app_admin: it may use the schema and select from its tables, with no other
     * privilege on either, and every other app or browser role has none at all.
     */
    private void checkAdminReadSchemas(JdbcClient jdbc, Set<String> violations) {
        for (String schema : adminReadSchemas) {
            for (String role : APP_AND_BROWSER_ROLES) {
                if (!role.equals("app_admin")) checkNoAccess(jdbc, role, schema, violations);
            }
            boolean creates = jdbc.sql("select has_schema_privilege('app_admin', :schema, 'CREATE')")
                    .param("schema", schema)
                    .query(Boolean.class)
                    .single();
            if (creates) violations.add(schema + ": app_admin may create objects in this schema");
            jdbc.sql("""
                            select n.nspname || '.' || c.relname || ': app_admin has ' || p
                            from pg_class c
                            join pg_namespace n on n.oid = c.relnamespace
                            cross join unnest(array['INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) p
                            where n.nspname = :schema and c.relkind in ('r', 'p', 'v', 'm')
                              and (has_table_privilege('app_admin', c.oid, p)
                                   or (p in ('INSERT', 'UPDATE', 'REFERENCES')
                                       and has_any_column_privilege('app_admin', c.oid, p)))""").param("schema", schema).query(String.class).list().forEach(violations::add);
        }
    }

    private static void checkNoAccess(JdbcClient jdbc, String role, String schema, Set<String> violations) {
        boolean usesSchema = jdbc.sql("""
                        select has_schema_privilege(:role, :schema, 'USAGE')
                               or has_schema_privilege(:role, :schema, 'CREATE')""")
                .param("role", role)
                .param("schema", schema)
                .query(Boolean.class)
                .single();
        if (usesSchema) violations.add(schema + ": " + role + " may use this schema");
        jdbc.sql("""
                        select n.nspname || '.' || c.relname
                        from pg_class c
                        join pg_namespace n on n.oid = c.relnamespace
                        where n.nspname = :schema and c.relkind in ('r', 'p', 'v', 'm')
                          and has_table_privilege(:role, c.oid,
                                                  'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')""")
                .param("role", role)
                .param("schema", schema)
                .query(String.class)
                .list()
                .forEach(table -> violations.add(table + ": " + role + " has privileges here"));
    }

    private static List<Map<String, Object>> policies(JdbcClient jdbc, String table) {
        return jdbc.sql("""
                        select policyname, permissive, cmd, roles::text as roles, qual, with_check
                        from pg_policies
                        where schemaname || '.' || tablename = :table""").param("table", table).query().listOfRows();
    }

    private static boolean exists(JdbcClient jdbc, String table) {
        return jdbc.sql("select to_regclass(:table) is not null")
                .param("table", table)
                .query(Boolean.class)
                .single();
    }

    private static String describe(Map<String, Object> policy) {
        return describe(
                (String) policy.get("policyname"),
                (String) policy.get("permissive"),
                (String) policy.get("cmd"),
                (String) policy.get("roles"),
                (String) policy.get("qual"),
                (String) policy.get("with_check"));
    }

    private static String describe(
            String name, String mode, String command, String roles, String using, String withCheck) {
        return normalize(name + " " + mode + " " + command + " to " + roles + " using " + (using == null ? "-" : using)
                + " check " + (withCheck == null ? "-" : withCheck));
    }

    private static String normalize(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }
}
