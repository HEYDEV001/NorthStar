package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.tenancy.TenantContext;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The step_sends migration's rules in the database (step 3.5b, data-model.md sections 4, 6 and 13): a message names an
 * outbound send's own tenant's lead, written once and readable by app_admin; an action replaces one failed step action
 * of its tenant, at most once, and only as a step's action; a template's category change is flagged with its time, and
 * only an update sets it.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class StepSendsSchemaTests {

    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    StepSendsSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    @Test
    void aMessageNamesAnOutboundSendsOwnTenantsLeadOnce() {
        UUID tenant = data.tenant();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), contact, conversation, null);
        UUID other = data.tenant();
        UUID theirLead = data.lead(other, data.workflowVersion(other), data.contact(other), null, null);

        UUID message = asSystem(tenant, jdbc -> outbound(jdbc, tenant, conversation, lead));
        assertThat(admin.sql("select lead_id from northstar.messages where id = :id")
                        .param("id", message)
                        .query(UUID.class)
                        .single())
                .isEqualTo(lead);
        assertThatThrownBy(() -> outbound(admin, tenant, conversation, theirLead))
                .as("another tenant's lead")
                .rootCause()
                .hasMessageContaining("messages_lead_fk");
        assertThatThrownBy(() -> admin.sql("""
                                insert into northstar.messages
                                  (tenant_id, conversation_id, lead_id, direction, sender_type, provider_message_id,
                                   type, body)
                                values (:t, :c, :lead, 'in', 'contact', :wamid, 'text', 'Hi')""")
                        .param("t", tenant)
                        .param("c", conversation)
                        .param("lead", lead)
                        .param("wamid", "wamid.TEST" + UUID.randomUUID())
                        .update())
                .as("an inbound message's lead is in its event")
                .rootCause()
                .hasMessageContaining("messages_lead_outbound");
        assertThat(appUserColumns("northstar.messages", "INSERT")).contains("lead_id");
        assertThat(appUserColumns("northstar.messages", "UPDATE")).doesNotContain("lead_id");
        assertThat(admin.sql("select has_column_privilege('app_admin', 'northstar.messages', 'lead_id', 'SELECT')")
                        .query(Boolean.class)
                        .single())
                .as("an ID the admin panel may read, unlike the text")
                .isTrue();
    }

    @Test
    void anActionReplacesOneFailedStepActionOfItsTenantOnce() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        UUID entry = UUID.randomUUID();
        UUID failed = action(tenant, lead, entry, "step:" + entry + ":0:send_thank_you", null, true);

        UUID replacement = asSystem(tenant, jdbc -> pending(jdbc, tenant, lead, entry, failed));
        assertThat(admin.sql("select replaces_action_id from northstar.actions where id = :id")
                        .param("id", replacement)
                        .query(UUID.class)
                        .single())
                .isEqualTo(failed);

        assertThatThrownBy(() -> action(tenant, lead, entry, "again:" + UUID.randomUUID(), failed, true))
                .as("a failed action is replaced once")
                .rootCause()
                .hasMessageContaining("actions_replaces_key");
        UUID loose = action(tenant, lead, entry, "loose:" + UUID.randomUUID(), null, true);
        assertThatThrownBy(() -> action(tenant, lead, entry, "plain:" + UUID.randomUUID(), loose, false))
                .as("only a step's action replaces one")
                .rootCause()
                .hasMessageContaining("actions_replaces_step");
        UUID other = data.tenant();
        UUID theirLead = data.lead(other, data.workflowVersion(other), data.contact(other), null, null);
        UUID theirs = action(other, theirLead, entry, "theirs:" + UUID.randomUUID(), null, true);
        assertThatThrownBy(() -> action(tenant, lead, entry, "foreign:" + UUID.randomUUID(), theirs, true))
                .as("another tenant's action")
                .rootCause()
                .hasMessageContaining("actions_replaces_fk");

        assertThat(appUserColumns("northstar.actions", "INSERT")).contains("replaces_action_id");
        assertThat(appUserColumns("northstar.actions", "UPDATE")).doesNotContain("replaces_action_id");
    }

    @Test
    void aCategoryChangeIsFlaggedWithItsTimeByAnUpdateOnly() {
        UUID tenant = data.tenant();
        UUID template = data.messageTemplate(tenant);

        assertThatThrownBy(() -> admin.sql("update northstar.message_templates set previous_category = 'UTILITY'"
                                + " where id = :id")
                        .param("id", template)
                        .update())
                .as("the category it had, and when it changed, together")
                .rootCause()
                .hasMessageContaining("message_templates_category_change_complete");
        int flagged =
                asSystem(tenant, jdbc -> jdbc.sql("""
                        update northstar.message_templates
                        set previous_category = 'UTILITY', category_changed_at = now(), category = 'MARKETING'
                        where id = :id""").param("id", template).update());
        assertThat(flagged).as("the system actor flags it").isOne();
        assertThat(appUserColumns("northstar.message_templates", "UPDATE"))
                .contains("previous_category", "category_changed_at");
        assertThat(appUserColumns("northstar.message_templates", "INSERT"))
                .doesNotContain("previous_category", "category_changed_at");
    }

    // Helpers.

    private static UUID outbound(JdbcClient jdbc, UUID tenant, UUID conversation, UUID lead) {
        return jdbc.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, lead_id, direction, sender_type, type, body, status)
                        values (:t, :c, :lead, 'out', 'system', 'text', 'Test text', 'queued') returning id""")
                .param("t", tenant)
                .param("c", conversation)
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    /** The template send replacing this failed one, inserted by the engine's role. */
    private static UUID pending(JdbcClient jdbc, UUID tenant, UUID lead, UUID entry, UUID replaces) {
        return jdbc.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at, stage_entry_id,
                           step_index, step_action, replaces_action_id)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now(), :entry, 0, 'send_thank_you',
                                :replaces)
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "step:" + entry + ":0:send_thank_you:template")
                .param("entry", entry)
                .param("replaces", replaces)
                .query(UUID.class)
                .single();
    }

    /** A failed action of the lead (a step's when step is true), replacing another when replaces is set. */
    private UUID action(UUID tenant, UUID lead, UUID entry, String key, UUID replaces, boolean step) {
        return admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, stage_entry_id, step_index,
                           step_action, replaces_action_id, last_error_class, last_error_code)
                        values (:t, :lead, 'test.fake', 'failed', :key, 'automatic', :entry, :index, :name, :replaces,
                                'permanent', 'window_closed_no_template')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", key)
                .param("entry", step ? entry : null)
                .param("index", step ? (Object) (short) 0 : null)
                .param("name", step ? "send_thank_you" : null)
                .param("replaces", replaces)
                .query(UUID.class)
                .single();
    }

    private <T> T asSystem(UUID tenant, Function<JdbcClient, T> work) {
        return app.as(tenant, TenantContext.SYSTEM_USER_ID, "system", work);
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
