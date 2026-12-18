package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The app's own step executors (steps 3.5c, 3.6c, 3.9c, 4.4c and 4.6a, workflow-spec.md section 5), with no fakes, against
 * Postgres with RLS on: {@code close}, {@code review_request}, {@code job}, {@code qualify} and {@code score} (no filter rules here) are the
 * types built so far, and every other type's step is
 * skipped as {@code not_built} through the engine's event processor, so a lead goes on as it did before steps ran. Each
 * type's step is named in backend-roadmap.md (step 3.5c); when one is built, this test changes with it. The real
 * close's sends are StepSendTests', the review request's ReviewRequestTests'.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class StepExecutorsTests {

    /** Every step type, seven in each of two stages; the second is entered on the next message. */
    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "first", "on": "message.received"}]},
               {"key": "first", "name": "First",
                "steps": [{"type": "qualify"}, {"type": "call"}, {"type": "site_visit"}, {"type": "quote"},
                          {"type": "payment", "params": {"kind": "full"}}, {"type": "invoice"}, {"type": "score"}],
                "exits": [{"to": "second", "on": "message.received"}]},
               {"key": "second", "name": "Second",
                "steps": [{"type": "schedule"}, {"type": "assign"}, {"type": "job"}, {"type": "batch_assign"},
                          {"type": "delivery"}, {"type": "review_request"}, {"type": "close"}]},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler job;
    private final StepExecutors executors;
    private final TestData data;
    private final JdbcClient admin;

    StepExecutorsTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired StepExecutors executors,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.executors = executors;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void theConfigIsOneFormatV2AcceptsWithEveryStepType() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONFIG), "shoot_production"))
                .isEmpty();
        assertThat(WorkflowGraph.parse(CONFIG).graph().steps("first").size()
                        + WorkflowGraph.parse(CONFIG).graph().steps("second").size())
                .isEqualTo(ConfigFormatV1.STEPS.size());
    }

    @Test
    void closeReviewRequestJobQualifyAndScoreAreTheStepTypesBuiltSoFar() {
        for (String type : ConfigFormatV1.STEPS.keySet()) {
            if ("close".equals(type)) {
                assertThat(executors.get(type)).get().isInstanceOf(CloseStep.class);
            } else if ("review_request".equals(type)) {
                assertThat(executors.get(type)).get().isInstanceOf(ReviewRequestStep.class);
            } else if ("job".equals(type)) {
                assertThat(executors.get(type)).get().isInstanceOf(JobStep.class);
            } else if ("qualify".equals(type)) {
                assertThat(executors.get(type)).get().isInstanceOf(QualifyStep.class);
            } else if ("score".equals(type)) {
                assertThat(executors.get(type)).get().isInstanceOf(ScoreStep.class);
            } else {
                assertThat(executors.get(type)).as(type).isEmpty();
            }
        }
    }

    @Test
    void everyOtherTypesStepIsSkippedAsNotBuiltAndTheLeadGoesOn() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID version = data.workflow(tenant, CONFIG).versionId();
        UUID contact = data.contact(tenant);
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", tenant)
                .param("contact", contact)
                .param("conversation", data.conversation(tenant, contact, null))
                .param("version", version)
                .query(UUID.class)
                .single();

        process(tenant, event(tenant, lead));
        UUID first = entry(lead);
        process(tenant, event(tenant, lead));

        assertThat(runs(first))
                .containsExactly(
                        "0|qualify|finished|",
                        "1|call|skipped|not_built",
                        "2|site_visit|skipped|not_built",
                        "3|quote|skipped|not_built",
                        "4|payment|skipped|not_built",
                        "5|invoice|skipped|not_built",
                        // Step 4.6b: the score waits for its score_lead action; the next message moves the lead on.
                        "6|score|started|");
        assertThat(admin.sql("select stage from northstar.leads where id = :id")
                        .param("id", lead)
                        .query(String.class)
                        .single())
                .isEqualTo("second");
        assertThat(runs(entry(lead)))
                .as("job with no tasks, and review_request and close with no message, create nothing and finish")
                .containsExactly(
                        "0|schedule|skipped|not_built",
                        "1|assign|skipped|not_built",
                        "2|job|finished|",
                        "3|batch_assign|skipped|not_built",
                        "4|delivery|skipped|not_built",
                        "5|review_request|finished|",
                        "6|close|finished|");
        assertThat(admin.sql("select type from northstar.actions where lead_id = :id")
                        .param("id", lead)
                        .query(String.class)
                        .list())
                .as("qualify creates nothing itself; these events name no client message, so no AI turn starts;"
                        + " score creates its score")
                .containsExactly("ai.score");
        assertThat(admin.sql("""
                        select count(*) from northstar.timeline_events
                        where lead_id = :id and type = 'step' and data->>'reason' = 'not_built'""").param("id", lead).query(Long.class).single())
                .as("each skip is on the lead's timeline")
                .isEqualTo(9L);
        assertThat(admin.sql("select count(*) from northstar.timers where lead_id = :id")
                        .param("id", lead)
                        .query(Long.class)
                        .single())
                .as("a review request with no message schedules nothing")
                .isZero();
    }

    private UUID event(UUID tenant, UUID lead) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private void process(UUID tenant, UUID event) {
        job.run(new ProcessEngineEvent(tenant, event));
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    /** index|type|status|reason, in step order. */
    private List<String> runs(UUID entry) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where stage_entry_id = :entry order by step_index""").param("entry", entry).query(String.class).list();
    }
}
