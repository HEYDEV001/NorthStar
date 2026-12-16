package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The timers migration's rules in the database (step 3.6a, data-model.md sections 3, 6, 10, 12 and 13): a timer is
 * scheduled once per key, for its own tenant's lead, fires no earlier than it is due, says why when cancelled and has
 * its fire time exactly when fired or done; app_user writes only its lifecycle columns; the timeline takes timer rows and events the
 * timer_cancelled outcome; a business's quiet hours are null or two different HH:MM times; an action names its own
 * tenant's timer, only with its lead, written once (step 3.6b); a step's timer names its step and action together, a
 * follow-up neither, and has one attempt (step 3.6c); an approval reminder names its own tenant's action, no stage entry
 * and no step, and has attempt 1 or 2, and no other timer names an action (step 3.7d).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TimersSchemaTests {

    private final JdbcClient admin;
    private final TestData data;

    TimersSchemaTests(@Autowired PostgresAdmin postgres) {
        this.admin = postgres.jdbc();
        this.data = new TestData(postgres);
    }

    @Test
    void aTimerIsScheduledOncePerKeyForItsOwnTenantsLead() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        UUID other = data.tenant();
        UUID theirLead = data.lead(other, data.workflowVersion(other), data.contact(other), null, null);

        insert(tenant, lead, "key:one", "now()", "now()");

        assertThatThrownBy(() -> insert(tenant, lead, "key:one", "now()", "now()"))
                .rootCause()
                .hasMessageContaining("timers_key");
        assertThatThrownBy(() -> insert(tenant, theirLead, "key:two", "now()", "now()"))
                .as("another tenant's lead")
                .rootCause()
                .hasMessageContaining("timers_lead_fk");
        assertThatThrownBy(() -> insert(tenant, lead, "key:three", "now()", "now() - interval '1 minute'"))
                .as("fired before it is due")
                .rootCause()
                .hasMessageContaining("timers_fire_after_due");
    }

    @Test
    void aCancelledTimerSaysWhyAndAFiredOneHasItsTime() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        UUID timer = insert(tenant, lead, "key:" + UUID.randomUUID(), "now()", "now()");

        assertThatThrownBy(() -> update(timer, "status = 'cancelled'"))
                .rootCause()
                .hasMessageContaining("timers_reason_complete");
        assertThatThrownBy(() -> update(timer, "status = 'fired'"))
                .as("fired with no time")
                .rootCause()
                .hasMessageContaining("timers_fired_complete");
        assertThatThrownBy(() -> update(timer, "reason = 'client_replied'"))
                .as("a scheduled timer has no reason")
                .rootCause()
                .hasMessageContaining("timers_reason_complete");

        update(timer, "status = 'fired', fired_at = now()");
        assertThatThrownBy(() -> update(timer, "status = 'done', fired_at = null"))
                .rootCause()
                .hasMessageContaining("timers_fired_complete");
        update(timer, "status = 'done', reason = 'message_missing'");
    }

    @Test
    void anActionNamesItsOwnTenantsTimerOnlyWithItsLeadOnce() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        UUID timer = insert(tenant, lead, "key:" + UUID.randomUUID(), "now()", "now()");
        UUID other = data.tenant();
        UUID theirLead = data.lead(other, data.workflowVersion(other), data.contact(other), null, null);
        UUID theirTimer = insert(other, theirLead, "key:" + UUID.randomUUID(), "now()", "now()");

        action(tenant, lead, timer);

        assertThatThrownBy(() -> action(tenant, null, timer))
                .as("a timer's action names its lead")
                .rootCause()
                .hasMessageContaining("actions_timer_lead");
        assertThatThrownBy(() -> action(tenant, lead, theirTimer))
                .as("another tenant's timer")
                .rootCause()
                .hasMessageContaining("actions_timer_fk");
        assertThat(appUserColumns("northstar.actions", "INSERT")).contains("timer_id");
        assertThat(appUserColumns("northstar.actions", "UPDATE")).doesNotContain("timer_id");
        assertThat(appUserColumns("northstar.actions", "INSERT"))
                .as("an action's later start is written once too (step 4.4b)")
                .contains("start_at");
        assertThat(appUserColumns("northstar.actions", "UPDATE")).doesNotContain("start_at");
    }

    @Test
    void aStepsTimerNamesItsStepAndActionTogetherAndAFollowUpNamesNeither() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);

        step(tenant, lead, "review_request", 1, "0", "'send_review_request'");

        for (String[] refused : List.of(
                new String[] {"review_request", "1", "null", "null"},
                new String[] {"review_request", "1", "0", "null"},
                new String[] {"review_request", "1", "10", "'send_review_request'"},
                new String[] {"review_request", "1", "0", "'Send Review'"},
                new String[] {"review_request", "2", "0", "'send_review_request'"},
                new String[] {"follow_up", "1", "0", "'send_review_request'"})) {
            assertThatThrownBy(
                            () -> step(tenant, lead, refused[0], Integer.parseInt(refused[1]), refused[2], refused[3]))
                    .as(String.join(" ", refused))
                    .rootCause()
                    .hasMessageContaining("timers_step_complete");
        }
        assertThatThrownBy(() -> step(tenant, lead, "reminder", 1, "0", "'send_review_request'"))
                .rootCause()
                .hasMessageContaining("timers_type_check");
        assertThat(appUserColumns("northstar.timers", "UPDATE")).doesNotContain("step_index", "step_action");
    }

    @Test
    void aReminderNamesItsOwnTenantsActionAndNoStageEntryOrStep() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        UUID action = waitingAction(tenant, lead);
        UUID other = data.tenant();
        UUID theirs =
                waitingAction(other, data.lead(other, data.workflowVersion(other), data.contact(other), null, null));

        reminder(tenant, lead, "approval_reminder", 1, "null", "'" + action + "'", "null");
        reminder(tenant, lead, "approval_reminder", 2, "null", "'" + action + "'", "null");

        for (String[] refused : List.of(
                new String[] {"approval_reminder", "1", "null", "null"},
                new String[] {"approval_reminder", "1", "gen_random_uuid()", "'" + action + "'"},
                new String[] {"approval_reminder", "3", "null", "'" + action + "'"},
                new String[] {"follow_up", "1", "gen_random_uuid()", "'" + action + "'"})) {
            assertThatThrownBy(() -> reminder(
                            tenant, lead, refused[0], Integer.parseInt(refused[1]), refused[2], refused[3], "null"))
                    .as(String.join(" ", refused))
                    .rootCause()
                    .hasMessageContaining("timers_reminder_complete");
        }
        assertThatThrownBy(() -> reminder(tenant, lead, "approval_reminder", 1, "null", "'" + action + "'", "0"))
                .as("a reminder has no step")
                .rootCause()
                .hasMessageContaining("timers_step_complete");
        assertThatThrownBy(() -> reminder(tenant, lead, "approval_reminder", 1, "null", "'" + theirs + "'", "null"))
                .as("another tenant's action")
                .rootCause()
                .hasMessageContaining("timers_action_fk");
        assertThat(appUserColumns("northstar.timers", "UPDATE")).doesNotContain("action_id");
    }

    @Test
    void appUserWritesOnlyATimersLifecycleColumns() {
        assertThat(appUserColumns("northstar.timers", "INSERT"))
                .containsExactlyInAnyOrder(
                        "id",
                        "tenant_id",
                        "lead_id",
                        "stage_entry_id",
                        "type",
                        "timer_key",
                        "attempt",
                        "step_index",
                        "step_action",
                        "action_id",
                        "task_id",
                        "started_at",
                        "due_at",
                        "fire_at",
                        "job_id",
                        "status");
        assertThat(appUserColumns("northstar.timers", "UPDATE"))
                .containsExactlyInAnyOrder("status", "reason", "fire_at", "job_id", "fired_at", "held_since");
        assertThat(admin.sql("select has_table_privilege('app_user', 'northstar.timers', 'DELETE')")
                        .query(Boolean.class)
                        .single())
                .isFalse();
    }

    @Test
    void theTimelineTakesTimerRowsAndEventsTheTimerCancelledOutcome() {
        UUID tenant = data.tenant();
        UUID contact = data.contact(tenant);
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), contact, null, null);

        admin.sql("""
                        insert into northstar.timeline_events
                          (tenant_id, lead_id, contact_id, type, actor_type, summary, data)
                        values (:t, :lead, :contact, 'timer', 'system', 'fired', '{}')""")
                .param("t", tenant)
                .param("lead", lead)
                .param("contact", contact)
                .update();
        admin.sql("""
                        insert into northstar.events
                          (tenant_id, lead_id, type, dedupe_key, processed_at, outcome)
                        values (:t, :lead, 'timer.fired', :key, now(), 'timer_cancelled')""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "timer.fired:" + UUID.randomUUID())
                .update();
    }

    @Test
    void aBusinesssQuietHoursAreNullOrTwoDifferentClockTimes() {
        UUID tenant = data.tenant();

        quietHours(tenant, null);
        quietHours(tenant, "{\"start\": \"21:00\", \"end\": \"09:00\"}");
        quietHours(tenant, "{\"start\": \"13:00\", \"end\": \"14:30\"}");

        for (String refused : List.of(
                "{\"start\": \"21:00\", \"end\": \"21:00\"}",
                "{\"start\": \"21:00\"}",
                "{\"start\": \"24:00\", \"end\": \"09:00\"}",
                "{\"start\": \"9:00\", \"end\": \"21:00\"}",
                "{\"start\": 21, \"end\": \"09:00\"}",
                "{\"start\": \"21:00\", \"end\": \"09:00\", \"days\": \"weekdays\"}",
                "[\"21:00\", \"09:00\"]")) {
            assertThatThrownBy(() -> quietHours(tenant, refused))
                    .as(refused)
                    .rootCause()
                    .hasMessageContaining("tenants_quiet_hours_shape");
        }
    }

    private UUID insert(UUID tenant, UUID lead, String key, String due, String fire) {
        return admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id)
                        values (:t, :lead, gen_random_uuid(), 'follow_up', :key, 1, now() - interval '1 hour', %s, %s,
                                gen_random_uuid())
                        returning id""".formatted(due, fire))
                .param("t", tenant)
                .param("lead", lead)
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private void step(UUID tenant, UUID lead, String type, int attempt, String stepIndex, String stepAction) {
        admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, step_index, step_action,
                           started_at, due_at, fire_at, job_id)
                        values (:t, :lead, gen_random_uuid(), :type, :key, :attempt, %s, %s, now(), now(), now(),
                                gen_random_uuid())""".formatted(stepIndex, stepAction))
                .param("t", tenant)
                .param("lead", lead)
                .param("type", type)
                .param("key", "step:" + UUID.randomUUID())
                .param("attempt", attempt)
                .update();
    }

    /** A timer of this type, attempt, stage entry, action and step index (SQL expressions; a step names its action). */
    private void reminder(
            UUID tenant, UUID lead, String type, int attempt, String stageEntry, String action, String stepIndex) {
        admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, action_id, step_index,
                           step_action, started_at, due_at, fire_at, job_id)
                        values (:t, :lead, %s, :type, :key, :attempt, %s, %s, %s, now(), now(), now(),
                                gen_random_uuid())""".formatted(stageEntry, action, stepIndex, "null".equals(stepIndex) ? "null" : "'send_quote'"))
                .param("t", tenant)
                .param("lead", lead)
                .param("type", type)
                .param("key", "approval:" + UUID.randomUUID())
                .param("attempt", attempt)
                .update();
    }

    private UUID waitingAction(UUID tenant, UUID lead) {
        return admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, approval)
                        values (:t, :lead, 'test.fake', 'needs_review', :key, 'approval', 'admin')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "test:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private void action(UUID tenant, UUID lead, UUID timer) {
        admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at, timer_id)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now(), :timer)""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "timer:" + UUID.randomUUID())
                .param("timer", timer)
                .update();
    }

    private void update(UUID timer, String set) {
        admin.sql("update northstar.timers set " + set + " where id = :id")
                .param("id", timer)
                .update();
    }

    private void quietHours(UUID tenant, String json) {
        admin.sql("update northstar.tenants set quiet_hours = cast(:q as jsonb) where id = :t")
                .param("q", json)
                .param("t", tenant)
                .update();
    }

    private List<String> appUserColumns(String table, String privilege) {
        return admin.sql("""
                        select attname from pg_attribute
                        where attrelid = cast(:table as regclass) and attnum > 0 and not attisdropped
                          and has_column_privilege('app_user', attrelid, attname, :privilege)""")
                .param("table", table)
                .param("privilege", privilege)
                .query(String.class)
                .list();
    }
}
