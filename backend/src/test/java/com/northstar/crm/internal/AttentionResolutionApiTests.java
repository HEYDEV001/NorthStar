package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.Attention;
import com.northstar.workflow.MoveReason;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Retry and Skip through the API (step 3.8b, workflow-spec.md section 10) and the real login path, against Postgres
 * with RLS on, on items seeded as the engine leaves them: a step's action that failed for good (an internal test action
 * of a quote step, created again as it was) and its stopped step. What each answers and records; approval by retrying
 * (an admin's or the assignee's, in approval mode) and none in automatic mode; every refusal with its code and nothing
 * changed; who may act on which item (P9, P11, a staff member's lead whose conversation is another member's); the
 * Idempotency-Key (P21); two members at once; and no tenant context (P10). The send paths, the engine and Skip's run
 * going on are {@code AttentionRetryTests}'.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AttentionResolutionApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "attention-resolution-api-test";

    // Work's one step is a quote; its send_quote waits for staff in approval mode (workflow-spec.md section 9).
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "quote"}]},
               {"key": "lost"},
               {"key": "needs_human", "name": "Needs Human"}
             ]}""";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;
    private final Attention attention;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    AttentionResolutionApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired PostgresAdmin postgres,
            @Autowired Attention attention) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
        this.attention = attention;
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    // Retry

    @Test
    void anAdminsRetryInApprovalModeIsTheirApprovalAndTheActionRunsAtOnce() {
        Team team = team(true);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);

        JsonNode resolved = json(retry(team.adminUser(), "failed_action", failed, key()), 200);

        assertThat(resolved.get("kind").stringValue()).isEqualTo("failed_action");
        assertThat(resolved.get("id").stringValue()).isEqualTo(failed.toString());
        assertThat(resolved.get("outcome").stringValue()).isEqualTo("retried");
        assertThat(resolved.get("leadId").stringValue()).isEqualTo(lead.id().toString());
        assertThat(resolved.get("stageEntryId").stringValue())
                .isEqualTo(lead.entry().toString());
        assertThat(resolved.get("stepIndex").intValue()).isZero();
        assertThat(resolved.get("replacesActionId").stringValue()).isEqualTo(failed.toString());
        assertThat(resolved.get("actionStatus").stringValue()).isEqualTo("pending");
        assertThat(resolved.get("reason").isNull()).isTrue();
        assertThat(resolved.get("resolvedBy").stringValue())
                .isEqualTo(team.adminMembership().toString());
        assertThat(resolved.get("resolvedAt").stringValue()).endsWith("Z");
        UUID retried = UUID.fromString(resolved.get("actionId").stringValue());
        assertThat(decision(retried))
                .as("created again as it was, waiting for staff, and approved by the admin retrying it")
                .isEqualTo("test.fake|staff|approval|retry:" + failed + "|send_quote|" + failed + "|approved|"
                        + team.adminMembership());
        assertThat(reminders(retried)).isEqualTo("1|cancelled|action_decided,2|cancelled|action_decided");
        assertThat(auditActions(team)).containsExactly("action.approved", "step.retried");
        assertThat(approvalRows(lead)).containsExactly("approved|" + team.adminMembership() + "|" + retried);
        assertThat(runStatus(lead)).isEqualTo("started|");
    }

    @Test
    void theAssigneesRetryIsTheirApprovalToo() {
        Team team = team(true);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID run = stoppedRun(team, lead, "action_cancelled");
        UUID cancelled = action(team, lead, "cancelled");

        JsonNode resolved = json(retry(team.staffUser(), "stopped_step", run, key()), 200);

        UUID retried = UUID.fromString(resolved.get("actionId").stringValue());
        assertThat(resolved.get("replacesActionId").stringValue())
                .as("a stopped step's Retry replaces its cancelled action")
                .isEqualTo(cancelled.toString());
        assertThat(decision(retried))
                .isEqualTo("test.fake|staff|approval|retry:" + cancelled + "|send_quote|" + cancelled + "|approved|"
                        + team.staff());
    }

    @Test
    void inAutomaticModeTheRetriedActionNeedsNoApproval() {
        Team team = team(false);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);

        UUID retried = UUID.fromString(json(retry(team.adminUser(), "failed_action", failed, key()), 200)
                .get("actionId")
                .stringValue());

        assertThat(decision(retried))
                .isEqualTo("test.fake|none|automatic|retry:" + failed + "|send_quote|" + failed + "||");
        assertThat(approvalRows(lead)).isEmpty();
        assertThat(auditActions(team)).containsExactly("step.retried");
    }

    // Skip

    @Test
    void skipAnswersWithTheReasonAndASkipReasonMustBeAFixedCode() {
        Team team = team(false);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);

        MvcTestResult invalid = skip(team.staffUser(), "failed_action", failed, "{\"reason\": \"because\"}", key());
        assertThat(invalid).hasStatus(400);
        assertThat(code(invalid)).isEqualTo("reason_invalid");
        assertThat(runStatus(lead)).isEqualTo("stopped|action_failed");

        JsonNode resolved = json(skip(team.staffUser(), "failed_action", failed, reason("price_too_high"), key()), 200);

        assertThat(resolved.get("outcome").stringValue()).isEqualTo("skipped");
        assertThat(resolved.get("reason").stringValue()).isEqualTo("price_too_high");
        assertThat(resolved.get("actionId").isNull()).isTrue();
        assertThat(resolved.get("resolvedBy").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(runStatus(lead)).isEqualTo("skipped|staff_skipped");
        assertThat(auditActions(team)).containsExactly("step.skipped");
    }

    @Test
    void needsHumanKeepsTheStepsEntryCurrentSoSkipWorksAndRetryWaitsForTheHandBack() {
        Team team = team(false);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);
        toNeedsHuman(lead);

        MvcTestResult retried = retry(team.adminUser(), "failed_action", failed, key());
        assertThat(retried).hasStatus(409);
        assertThat(code(retried)).isEqualTo("automation_paused");

        assertThat(skip(team.adminUser(), "failed_action", failed, reason("other"), key()))
                .hasStatus(200);
        assertThat(runStatus(lead)).isEqualTo("skipped|staff_skipped");
    }

    // Refusals

    @Test
    void eachRefusalHasItsCodeAndChangesNothing() {
        Team team = team(false);

        Lead acknowledgeOnly = lead(team, team.staff(), team.staff());
        UUID unrelated = action(team, acknowledgeOnly, "failed");
        assertRefused(team, "failed_action", unrelated, 409, "acknowledge_only");

        Lead closed = lead(team, team.staff(), team.staff());
        UUID closedFailed = failedStep(team, closed);
        // Closed while the request read it: the step's entry is still the lead's.
        admin.sql("update northstar.leads set stage = 'lost', closed_at = now() where id = :id")
                .param("id", closed.id())
                .update();
        assertRefused(team, "failed_action", closedFailed, 409, "lead_closed");

        Lead handled = lead(team, team.staff(), team.staff());
        UUID handledFailed = failedStep(team, handled);
        assertThat(retry(team.adminUser(), "failed_action", handledFailed, key()))
                .hasStatus(200);
        assertRefused(team, "failed_action", handledFailed, 409, "already_handled");

        assertRefused(team, "event_failed", UUID.randomUUID(), 404, "not_found");
        assertRefused(team, "no_such_kind", handledFailed, 404, "not_found");
        assertThat(retry(team.adminUser(), "failed_action", handledFailed, null))
                .as("no Idempotency-Key")
                .hasStatus(400);
    }

    @Test
    void P11_staffActOnlyOnTheirOwnLeadsAndConversationsAndTheRestIsTheSame404() {
        Team team = team(false);
        Lead colleagues = lead(team, team.colleague(), team.colleague());
        UUID colleaguesFailed = failedStep(team, colleagues);
        Lead otherConversation = lead(team, team.staff(), team.colleague());
        UUID otherConversationFailed = failedStep(team, otherConversation);

        for (UUID id : List.of(colleaguesFailed, otherConversationFailed)) {
            MvcTestResult retried = retry(team.staffUser(), "failed_action", id, key());
            MvcTestResult skipped = skip(team.staffUser(), "failed_action", id, reason("other"), key());
            MvcTestResult missing = retry(team.staffUser(), "failed_action", UUID.randomUUID(), key());
            assertThat(retried).hasStatus(404);
            assertThat(skipped).hasStatus(404);
            assertThat(withoutRequestDetails(body(retried))).isEqualTo(withoutRequestDetails(body(missing)));
        }
        assertThat(runStatus(colleagues)).isEqualTo("stopped|action_failed");
        assertThat(runStatus(otherConversation)).isEqualTo("stopped|action_failed");

        assertThat(retry(team.colleagueUser(), "failed_action", colleaguesFailed, key()))
                .as("the assignee may")
                .hasStatus(200);
        assertThat(retry(team.adminUser(), "failed_action", otherConversationFailed, key()))
                .as("an admin may, in any conversation")
                .hasStatus(200);
    }

    @Test
    void P9_anotherBusinessesItemIsNotFound() {
        Team team = team(false);
        Team other = team(false);
        Lead lead = lead(other, other.staff(), other.staff());
        UUID failed = failedStep(other, lead);

        assertThat(retry(team.adminUser(), "failed_action", failed, key())).hasStatus(404);
        assertThat(skip(team.adminUser(), "failed_action", failed, reason("other"), key()))
                .hasStatus(404);
        assertThat(runStatus(lead)).isEqualTo("stopped|action_failed");
    }

    @Test
    void P21_aRepeatAnswersWithTheSameResolutionAndAReusedKeyIs422() {
        Team team = team(false);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);
        Lead second = lead(team, team.staff(), team.staff());
        UUID secondFailed = failedStep(team, second);
        String key = key();

        String first = body(retry(team.staffUser(), "failed_action", failed, key));
        MvcTestResult repeat = retry(team.staffUser(), "failed_action", failed, key);

        assertThat(repeat).hasStatus(200);
        assertThat(JSON.readTree(body(repeat))).isEqualTo(JSON.readTree(first));
        assertThat(replacements(failed)).as("one Retry").isOne();
        MvcTestResult reused = retry(team.staffUser(), "failed_action", secondFailed, key);
        assertThat(reused).hasStatus(422);
        assertThat(code(reused)).isEqualTo("idempotency_key_reused");
        assertThat(runStatus(second)).isEqualTo("stopped|action_failed");

        String skipKey = key();
        String skipped = body(skip(team.staffUser(), "failed_action", secondFailed, reason("other"), skipKey));
        assertThat(JSON.readTree(body(skip(team.staffUser(), "failed_action", secondFailed, reason("other"), skipKey))))
                .isEqualTo(JSON.readTree(skipped));
        MvcTestResult otherReason =
                skip(team.staffUser(), "failed_action", secondFailed, reason("client_request"), skipKey);
        assertThat(otherReason).hasStatus(422);
    }

    @Test
    void twoMembersRetryingOneItemAtOnceMakeOneRetry() throws Exception {
        Team team = team(false);
        Lead lead = lead(team, team.staff(), team.staff());
        UUID failed = failedStep(team, lead);

        List<MvcTestResult> results = together(List.of(
                () -> retry(team.adminUser(), "failed_action", failed, key()),
                () -> retry(team.staffUser(), "failed_action", failed, key())));

        assertThat(results.stream().map(result -> result.getResponse().getStatus()))
                .containsExactlyInAnyOrder(200, 409);
        MvcTestResult lost = results.stream()
                .filter(result -> result.getResponse().getStatus() == 409)
                .findFirst()
                .orElseThrow();
        assertThat(code(lost)).isEqualTo("already_handled");
        assertThat(replacements(failed)).isOne();
    }

    @Test
    void P10_withoutATenantContextNothingIsRetriedOrSkipped() {
        assertThatThrownBy(() -> attention.retry(Attention.Kind.FAILED_ACTION, UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> attention.skip(
                        Attention.Kind.FAILED_ACTION, UUID.randomUUID(), MoveReason.OTHER, UUID.randomUUID()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> attention.resolution(UUID.randomUUID()))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Seeding, as the engine leaves its rows

    /** A business on {@link #CONFIG} in this approval mode, with an admin and two staff members. */
    private record Team(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague) {}

    private Team team(boolean approvalMode) {
        TestData.Member owner = data.member("admin");
        data.workflow(owner.tenantId(), CONFIG);
        data.approvalMode(owner.tenantId(), approvalMode);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Team(
                owner.tenantId(), owner.userId(), owner.membershipId(), staffUser, staff, colleagueUser, colleague);
    }

    private record Lead(UUID id, UUID entry) {}

    /** A lead in Work with its stage entry, assigned to one member, its conversation to another (or the same). */
    private Lead lead(Team team, UUID assignee, UUID conversationAssignee) {
        UUID contact = data.contact(team.tenant());
        UUID conversation = data.conversation(team.tenant(), contact, conversationAssignee);
        UUID entry = UUID.randomUUID();
        UUID id = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        select :t, :contact, :conversation, current_version_id, 'work', 'direct', :entry, :assignee
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", team.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("entry", entry)
                .param("assignee", assignee)
                .query(UUID.class)
                .single();
        return new Lead(id, entry);
    }

    /** The quote step stopped by its send_quote, which failed for good: the failed action. */
    private UUID failedStep(Team team, Lead lead) {
        stoppedRun(team, lead, "action_failed");
        return action(team, lead, "failed");
    }

    private UUID stoppedRun(Team team, Lead lead, String reason) {
        return admin.sql("""
                        insert into northstar.step_runs
                          (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status, reason)
                        values (:t, :lead, :entry, 'work', 0, 'quote', 'stopped', :reason)
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("entry", lead.entry())
                .param("reason", reason)
                .query(UUID.class)
                .single();
    }

    /**
     * The quote step's send_quote, an internal test action, failed for good or cancelled; a failed one with no step
     * run stopped for it is a failed action outside a stopped step.
     */
    private UUID action(Team team, Lead lead, String status) {
        UUID id = UUID.randomUUID();
        boolean failed = "failed".equals(status);
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, attempts, last_attempt_at,
                           last_error_class, last_error_code, cancel_reason, stage_entry_id, step_index, step_action)
                        values (:id, :t, :lead, 'test.fake', :status, :key, 'automatic', 1, now(), :class, :code,
                                :cancel, :entry, 0, 'send_quote')""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("status", status)
                .param("key", "step:" + lead.entry() + ":0:send_quote")
                .param("class", failed ? "permanent" : null)
                .param("code", failed ? "invalid_input" : null)
                .param("cancel", failed ? null : "taken_over")
                .param("entry", lead.entry())
                .update();
        return id;
    }

    private void toNeedsHuman(Lead lead) {
        admin.sql("""
                        update northstar.leads
                        set previous_stage = stage, stage = 'needs_human', previous_stage_entry_id = stage_entry_id,
                            stage_entry_id = gen_random_uuid()
                        where id = :id""").param("id", lead.id()).update();
    }

    // Requests

    private MvcTestResult retry(UUID user, String kind, UUID id, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/attention/" + kind + "/" + id + "/retry")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private MvcTestResult skip(UUID user, String kind, UUID id, String body, String idempotencyKey) {
        return mvc.post()
                .uri("/api/v1/attention/" + kind + "/" + id + "/skip")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private static String reason(String code) {
        return "{\"reason\": \"" + code + "\"}";
    }

    /** Retry and Skip are both refused with this status and code, and the business's rows are as they were. */
    private void assertRefused(Team team, String kind, UUID id, int status, String code) {
        long actions = count("actions", team);
        long events = count("events", team);
        long runs = admin.sql("select count(*) from northstar.step_runs where tenant_id = :t and status = 'stopped'")
                .param("t", team.tenant())
                .query(Long.class)
                .single();
        for (MvcTestResult result : List.of(
                retry(team.adminUser(), kind, id, key()), skip(team.adminUser(), kind, id, reason("other"), key()))) {
            assertThat(result).as(body(result)).hasStatus(status);
            assertThat(code(result)).isEqualTo(code);
        }
        assertThat(count("actions", team)).isEqualTo(actions);
        assertThat(count("events", team)).isEqualTo(events);
        assertThat(admin.sql("select count(*) from northstar.step_runs where tenant_id = :t and status = 'stopped'")
                        .param("t", team.tenant())
                        .query(Long.class)
                        .single())
                .isEqualTo(runs);
    }

    /** Runs the requests at once, each on its own thread, released together; each waits at most a minute. */
    private List<MvcTestResult> together(List<Callable<MvcTestResult>> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MvcTestResult>> futures = new ArrayList<>();
        for (Callable<MvcTestResult> request : requests) {
            futures.add(threads.submit(() -> {
                ready.countDown();
                if (!go.await(1, TimeUnit.MINUTES)) throw new IllegalStateException("Never released");
                return request.call();
            }));
        }
        assertThat(ready.await(1, TimeUnit.MINUTES)).isTrue();
        go.countDown();
        List<MvcTestResult> results = new ArrayList<>();
        for (Future<MvcTestResult> future : futures) results.add(future.get(1, TimeUnit.MINUTES));
        return results;
    }

    // Reading

    /** type|approval|mode|key|step action|replaces|decision|approver of an action. */
    private String decision(UUID action) {
        return admin.sql("""
                        select type || '|' || coalesce(approval, 'none') || '|' || mode || '|' || idempotency_key
                               || '|' || step_action || '|' || replaces_action_id || '|'
                               || coalesce(review_decision, '') || '|'
                               || coalesce(cast(approver_membership_id as text), '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** attempt|status|reason of the action's approval reminders, by attempt (empty: none). */
    private String reminders(UUID action) {
        return admin.sql("""
                        select coalesce(string_agg(attempt || '|' || status || '|' || coalesce(reason, ''), ','
                                                   order by attempt), '')
                        from northstar.timers where action_id = :id""").param("id", action).query(String.class).single();
    }

    private List<String> auditActions(Team team) {
        return admin.sql("select action from northstar.audit_log where tenant_id = :t order by created_at, action")
                .param("t", team.tenant())
                .query(String.class)
                .list();
    }

    /** summary|actor|ref of the lead's approval rows. */
    private List<String> approvalRows(Lead lead) {
        return admin.sql("""
                        select summary || '|' || actor_membership_id || '|' || ref_id
                        from northstar.timeline_events where lead_id = :lead and type = 'approval'""").param("lead", lead.id()).query(String.class).list();
    }

    /** status|reason of the lead's step run. */
    private String runStatus(Lead lead) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.step_runs where lead_id = :lead")
                .param("lead", lead.id())
                .query(String.class)
                .single();
    }

    private long replacements(UUID action) {
        return admin.sql("select count(*) from northstar.actions where replaces_action_id = :id")
                .param("id", action)
                .query(Long.class)
                .single();
    }

    private long count(String table, Team team) {
        return admin.sql("select count(*) from northstar." + table + " where tenant_id = :t")
                .param("t", team.tenant())
                .query(Long.class)
                .single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getMvcResult().getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The error body without its request-specific details (the request ID and the ID asked for). */
    private static String withoutRequestDetails(String body) {
        JsonNode error = JSON.readTree(body);
        return error.get("code").stringValue() + "|" + error.get("message").stringValue();
    }

    private static String code(MvcTestResult result) {
        return JSON.readTree(body(result)).get("code").stringValue();
    }
}
