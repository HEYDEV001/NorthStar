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
 * What the database itself holds about {@code media_texts} since step 4.5b (data-model.md sections 4, 12 and 13),
 * whatever path a write takes: staff only the rows of their assigned conversations, a row only from the system actor,
 * insert-only, one per message, and either a text with its model or the fixed code of why there is none.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class MediaTextsSchemaTests {

    private static final UUID SYSTEM_USER = new UUID(0, 0);

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    MediaTextsSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin and a staff member, and a message in their conversation, a colleague's and nobody's. */
    private record Shop(TestData.Member owner, UUID staffUser, UUID mine, UUID theirs, UUID unassigned) {

        UUID tenant() {
            return owner.tenantId();
        }
    }

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        UUID colleague = data.membership(tenant, data.user(), "staff", "active");
        return new Shop(owner, staffUser, message(tenant, staff), message(tenant, colleague), message(tenant, null));
    }

    private UUID message(UUID tenant, UUID assignee) {
        return data.message(tenant, data.conversation(tenant, data.contact(tenant), assignee));
    }

    /** A row for the message, as SQL; kind, text, reason and model as SQL literals. */
    private static String row(UUID tenant, UUID message, String kind, String text, String reason, String model) {
        return "insert into northstar.media_texts (tenant_id, message_id, kind, text, reason, model) values ('" + tenant
                + "', '" + message + "', " + kind + ", " + text + ", " + reason + ", " + model + ")";
    }

    private static String transcript(UUID tenant, UUID message) {
        return row(tenant, message, "'transcript'", "'Test words'", "null", "'fake-model'");
    }

    private int asSystem(UUID tenant, String sql) {
        return update(tenant, SYSTEM_USER, "system", sql);
    }

    private int update(UUID tenant, UUID user, String role, String sql) {
        return app.as(tenant, user, role, jdbc -> jdbc.sql(sql).update());
    }

    private List<UUID> messagesOfRowsSeenBy(UUID tenant, UUID user, String role) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("select message_id from northstar.media_texts")
                        .query(UUID.class)
                        .list());
    }

    @Test
    void P11_staffSeeOnlyTheTextsOfTheirAssignedConversations() {
        Shop shop = shop();
        for (UUID message : List.of(shop.mine(), shop.theirs(), shop.unassigned())) {
            asSystem(shop.tenant(), transcript(shop.tenant(), message));
        }

        assertThat(messagesOfRowsSeenBy(shop.tenant(), shop.staffUser(), "staff"))
                .containsExactly(shop.mine());
        assertThat(messagesOfRowsSeenBy(shop.tenant(), shop.owner().userId(), "admin"))
                .containsExactlyInAnyOrder(shop.mine(), shop.theirs(), shop.unassigned());
        assertThat(messagesOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).hasSize(3);
    }

    @Test
    void onlyTheSystemActorWritesWhatTheAiRead() {
        Shop shop = shop();
        String byAMember = transcript(shop.tenant(), shop.mine());
        assertThatThrownBy(() -> update(shop.tenant(), shop.owner().userId(), "admin", byAMember))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> update(shop.tenant(), shop.staffUser(), "staff", byAMember))
                .as("not even in their own conversation")
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThat(asSystem(shop.tenant(), byAMember)).isOne();
    }

    @Test
    void P9_anotherBusinessesTextsAreNeverSeenOrWritten() {
        Shop shop = shop();
        Shop other = shop();
        asSystem(other.tenant(), transcript(other.tenant(), other.mine()));

        assertThat(messagesOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).isEmpty();
        assertThatThrownBy(() -> asSystem(shop.tenant(), transcript(other.tenant(), other.theirs())))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> asSystem(shop.tenant(), transcript(shop.tenant(), other.theirs())))
                .as("its own tenant ID with another business's message")
                .rootCause()
                .hasMessageContaining("media_texts_message_fk");
    }

    @Test
    void P10_withNoTenantContextNoTextIsSeenOrWritten() {
        Shop shop = shop();
        asSystem(shop.tenant(), transcript(shop.tenant(), shop.mine()));

        assertThat(app.<Long>withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.media_texts")
                        .query(Long.class)
                        .single()))
                .isZero();
        String sql = transcript(shop.tenant(), shop.theirs());
        assertThatThrownBy(() -> app.withoutContext(jdbc -> jdbc.sql(sql).update()))
                .rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    void aTextIsNeverChangedOrDeletedAndItsTimeIsTheDatabases() {
        Shop shop = shop();
        asSystem(shop.tenant(), transcript(shop.tenant(), shop.mine()));
        for (String statement : List.of(
                "update northstar.media_texts set text = 'Other words'",
                "delete from northstar.media_texts",
                "truncate northstar.media_texts",
                transcript(shop.tenant(), shop.theirs())
                        .replace("model)", "model, created_at)")
                        .replaceFirst("'fake-model'\\)$", "'fake-model', now())"))) {
            for (String role : List.of("admin", "staff", "system")) {
                UUID user = switch (role) {
                    case "admin" -> shop.owner().userId();
                    case "staff" -> shop.staffUser();
                    default -> SYSTEM_USER;
                };
                assertThatThrownBy(() -> update(shop.tenant(), user, role, statement))
                        .as(role + ": " + statement)
                        .rootCause()
                        .hasMessageContaining("permission denied");
            }
        }
    }

    @Test
    void P1_aMessageHasOneRow() {
        Shop shop = shop();
        assertThat(asSystem(shop.tenant(), transcript(shop.tenant(), shop.mine())))
                .isOne();
        assertThatThrownBy(() -> asSystem(
                        shop.tenant(), row(shop.tenant(), shop.mine(), "'transcript'", "null", "'no_text'", "null")))
                .rootCause()
                .hasMessageContaining("media_texts_one_per_message");
    }

    @Test
    void aRowHoldsATextWithItsModelOrTheReasonThereIsNone() {
        Shop shop = shop();
        UUID tenant = shop.tenant();
        assertThat(asSystem(tenant, row(tenant, shop.mine(), "'description'", "repeat('न', 10000)", "null", "'m'")))
                .isOne();
        assertThat(asSystem(tenant, row(tenant, shop.theirs(), "'transcript'", "null", "'no_text'", "null")))
                .isOne();
        String[][] refused = {
            {"'summary'", "'Words'", "null", "'m'", "media_texts_kind_check"},
            {"'transcript'", "''", "null", "'m'", "media_texts_text_check"},
            {"'transcript'", "repeat('a', 10001)", "null", "'m'", "media_texts_text_check"},
            {"'transcript'", "null", "'Free text, not a code'", "null", "media_texts_reason_check"},
            {"'transcript'", "'Words'", "'no_text'", "'m'", "media_texts_text_or_reason"},
            {"'transcript'", "null", "null", "null", "media_texts_text_or_reason"},
            {"'transcript'", "'Words'", "null", "null", "media_texts_model_with_text"},
            {"'transcript'", "null", "'no_text'", "'m'", "media_texts_model_with_text"},
            {"'transcript'", "'Words'", "null", "''", "media_texts_model_check"},
        };
        for (String[] each : refused) {
            String sql = row(tenant, shop.unassigned(), each[0], each[1], each[2], each[3]);
            assertThatThrownBy(() -> asSystem(tenant, sql)).as(sql).rootCause().hasMessageContaining(each[4]);
        }
    }

    @Test
    void theEngineTakesTheEndOfADownload() {
        Shop shop = shop();
        assertThat(admin.sql("""
                        insert into northstar.events (tenant_id, type, dedupe_key)
                        values (:t, 'message.media', :key) returning type""")
                        .param("t", shop.tenant())
                        .param("key", "message.media:" + shop.mine())
                        .query(String.class)
                        .single())
                .isEqualTo("message.media");
    }
}
