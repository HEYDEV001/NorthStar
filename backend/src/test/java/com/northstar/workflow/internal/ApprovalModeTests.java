package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.internal.FakeStepExecutors.Create;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Which actions wait for review, and for whom (step 3.7a, workflow-spec.md section 9), through the engine's event
 * processor with fake step executors, against Postgres with RLS on: the business's approval mode decides whatever the
 * config's {@code approval_mode} and a stage's {@code approval} say, in both directions; the rows that wait in either
 * mode wait in automatic mode too, and an executor can ask for an admin (a quote above its discount limit); the rows
 * that never wait run in approval mode; switching modes leaves waiting actions waiting; and a lead on an older version
 * follows the business's mode (W36). Each action records the mode it was created in and who may approve it.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
class ApprovalModeTests {

    private final ProcessEngineEventHandler job;
    private final FakeStepExecutors.FakeSteps steps;
    private final TestData data;
    private final JdbcClient admin;

    ApprovalModeTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired FakeStepExecutors.FakeSteps steps,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.steps = steps;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void theBusinessesApprovalModeDecidesWhateverTheConfigSays() {
        TestData.Member reviewing = data.member("admin");
        data.approvalMode(reviewing.tenantId(), true);
        data.workflow(reviewing.tenantId(), config("\"approval_mode\": false,", "\"approval\": false,", "quote"));
        UUID waits = lead(reviewing.tenantId(), null);
        TestData.Member automatic = data.member("admin");
        data.approvalMode(automatic.tenantId(), false);
        data.workflow(automatic.tenantId(), config("\"approval_mode\": true,", "\"approval\": true,", "quote"));
        UUID runs = lead(automatic.tenantId(), null);

        enterWork(reviewing.tenantId(), waits);
        enterWork(automatic.tenantId(), runs);

        assertThat(action(waits, "send_quote"))
                .as("the config's automatic mode and the stage's approval false are ignored")
                .isEqualTo("needs_review|approval|staff");
        assertThat(action(runs, "send_quote"))
                .as("the config's approval mode and the stage's approval true are ignored")
                .isEqualTo("pending|automatic|none");
    }

    @Test
    void theRowsThatWaitInEitherModeWaitInAutomaticModeAndAnExecutorCanAskForAnAdmin() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), false);
        data.workflow(owner.tenantId(), config("", "", "delivery"));
        UUID delivered = lead(owner.tenantId(), null);
        steps.plan(delivered, "delivery", new Create("send_delivery", FakeActionHandlers.CONTACT_TYPE, true));
        UUID aboveLimit = lead(owner.tenantId(), null);
        steps.plan(
                aboveLimit,
                "delivery",
                new Create("send_delivery", FakeActionHandlers.CONTACT_TYPE, true, ActionApproval.ADMIN));

        enterWork(owner.tenantId(), delivered);
        enterWork(owner.tenantId(), aboveLimit);

        assertThat(action(delivered, "send_delivery"))
                .as("a delivery waits for staff in automatic mode, its step saying nothing")
                .isEqualTo("needs_review|automatic|staff");
        assertThat(action(aboveLimit, "send_delivery"))
                .as("an executor asking for an admin gets one")
                .isEqualTo("needs_review|automatic|admin");

        TestData.Member other = data.member("admin");
        data.approvalMode(other.tenantId(), true);
        data.workflow(other.tenantId(), config("", "", "quote"));
        UUID quote = lead(other.tenantId(), null);
        steps.plan(
                quote, "quote", new Create("send_quote", FakeActionHandlers.CONTACT_TYPE, true, ActionApproval.ADMIN));
        enterWork(other.tenantId(), quote);
        assertThat(action(quote, "send_quote"))
                .as("a quote above its discount limit asks for an admin in approval mode too")
                .isEqualTo("needs_review|approval|admin");
    }

    @Test
    void theRowsThatNeverWaitRunInApprovalMode() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        data.workflow(owner.tenantId(), config("", "\"approval\": true,", "schedule"));
        UUID lead = lead(owner.tenantId(), null);
        steps.plan(
                lead,
                "schedule",
                new Create("hold_slot", FakeActionHandlers.TYPE, false),
                new Create("create_events", FakeActionHandlers.TYPE, false));

        enterWork(owner.tenantId(), lead);

        assertThat(action(lead, "hold_slot")).isEqualTo("pending|approval|none");
        assertThat(action(lead, "create_events")).isEqualTo("pending|approval|none");
    }

    @Test
    void switchingModesLeavesWaitingActionsWaitingAndNewOnesFollowTheNewMode() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        data.workflow(owner.tenantId(), config("", "", "quote"));
        UUID before = lead(owner.tenantId(), null);
        enterWork(owner.tenantId(), before);
        assertThat(action(before, "send_quote")).isEqualTo("needs_review|approval|staff");

        data.approvalMode(owner.tenantId(), false);
        UUID after = lead(owner.tenantId(), null);
        enterWork(owner.tenantId(), after);

        assertThat(action(before, "send_quote"))
                .as("it keeps waiting, in the mode it was created in")
                .isEqualTo("needs_review|approval|staff");
        assertThat(action(after, "send_quote")).isEqualTo("pending|automatic|none");
    }

    @Test
    void W36_aLeadOnAnOlderVersionFollowsTheBusinessesMode() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        TestData.Published v1 =
                data.workflow(owner.tenantId(), config("\"approval_mode\": false,", "\"approval\": false,", "quote"));
        UUID onV1 = lead(owner.tenantId(), v1.versionId());
        UUID version2 = data.publish(
                owner.tenantId(),
                v1.workflowId(),
                2,
                config("\"approval_mode\": true,", "\"approval\": true,", "quote"));
        UUID onV2 = lead(owner.tenantId(), version2);

        enterWork(owner.tenantId(), onV1);
        enterWork(owner.tenantId(), onV2);

        assertThat(version(onV1)).as("it keeps its version").isEqualTo(v1.versionId());
        assertThat(action(onV1, "send_quote")).isEqualTo("needs_review|approval|staff");
        assertThat(action(onV2, "send_quote")).isEqualTo("needs_review|approval|staff");

        data.approvalMode(owner.tenantId(), false);
        UUID laterOnV1 = lead(owner.tenantId(), v1.versionId());
        enterWork(owner.tenantId(), laterOnV1);
        assertThat(action(laterOnV1, "send_quote"))
                .as("its config's approval_mode false was never what decided")
                .isEqualTo("pending|automatic|none");
    }

    // Helpers

    /**
     * New moves to Work on a message; Work holds one step of this type (a delivery saying nothing of approval); Done
     * ends it. topLevel and stage are members written into the document and into Work (each ending in a comma), or
     * empty.
     */
    private static String config(String topLevel, String stage, String stepType) {
        return """
                {"schema_version": 2, "template": "shoot_production", TOP
                 "stages": [
                   {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
                   {"key": "work", "name": "Work", STAGE "steps": [{"type": "TYPE"}]},
                   {"key": "done", "name": "Done"},
                   {"key": "needs_human"}
                 ]}""".replace("TOP", topLevel).replace("STAGE", stage).replace("TYPE", stepType);
    }

    /** A lead in New for a new contact with a conversation, on this version (null: the business's current one). */
    private UUID lead(UUID tenant, UUID version) {
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        select :t, :contact, :conversation, coalesce(cast(:version as uuid), current_version_id), 'new',
                               'direct', gen_random_uuid()
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", tenant)
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", version)
                .query(UUID.class)
                .single();
    }

    /** A message moves the lead into Work, whose step starts. */
    private void enterWork(UUID tenant, UUID lead) {
        UUID event = admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        job.run(new ProcessEngineEvent(tenant, event));
        assertThat(admin.sql("select stage from northstar.leads where id = :id")
                        .param("id", lead)
                        .query(String.class)
                        .single())
                .isEqualTo("work");
    }

    /** status|mode|approval (none) of the lead's action of this step action name. */
    private String action(UUID lead, String name) {
        return admin.sql("""
                        select status || '|' || mode || '|' || coalesce(approval, 'none')
                        from northstar.actions where lead_id = :lead and step_action = :name""")
                .param("lead", lead)
                .param("name", name)
                .query(String.class)
                .single();
    }

    private UUID version(UUID lead) {
        return admin.sql("select workflow_version_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }
}
