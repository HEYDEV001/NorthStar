package com.northstar.reporting.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.AppUserDatabase;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import com.northstar.contacts.ContactMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadScoreReads;
import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The score dashboard (step 4.8, workflow-spec.md section 11, The score dashboard), through the real login path against
 * Postgres with RLS on: the range's leads by band and by source, in the business's timezone with both dates included;
 * the default range and the refused ones; the Hot leads no member has contacted; counts and IDs only; a read-only
 * transaction; and whose leads count (P9, P10, P11), RLS alone narrowing a staff member's.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ScoreDashboardApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DASHBOARD = "/api/v1/dashboards/lead-score";
    private static final Instant DAY = Instant.parse("2026-11-10T06:00:00Z");

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final LeadScoreReads reads;
    private final ContactMessages messages;
    private final ScoreDashboard dashboard;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    ScoreDashboardApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired PostgresAdmin postgres,
            @Autowired AppUserDatabase app,
            @Autowired LeadScoreReads reads,
            @Autowired ContactMessages messages,
            @Autowired ScoreDashboard dashboard,
            @Autowired JdbcClient jdbc,
            @Autowired PlatformTransactionManager transactionManager) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
        this.app = app;
        this.reads = reads;
        this.messages = messages;
        this.dashboard = dashboard;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** A business with an admin and two staff members. */
    private record Shop(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague,
            UUID version) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        UUID colleagueUser = data.user();
        return new Shop(
                tenant,
                owner.userId(),
                owner.membershipId(),
                staffUser,
                data.membership(tenant, staffUser, "staff", "active"),
                colleagueUser,
                data.membership(tenant, colleagueUser, "staff", "active"),
                data.workflowVersion(tenant));
    }

    /** A lead and its conversation, both the assignee's. */
    private record Lead(UUID id, UUID conversation) {}

    /**
     * A lead of a new contact with a conversation, assigned to the membership, created at the time, with this origin,
     * band and score (null: none), written as the table owner. A {@code junk} band puts it in Junk, closed.
     */
    private Lead lead(Shop shop, UUID assignee, String origin, String band, Integer score, Instant createdAt) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, assignee);
        UUID lead = data.lead(shop.tenant(), shop.version(), contact, conversation, assignee);
        set(lead, origin, band, score, createdAt);
        return new Lead(lead, conversation);
    }

    private Lead hot(Shop shop, UUID assignee, Instant createdAt) {
        return lead(shop, assignee, "direct", "hot", 85, createdAt);
    }

    private void set(UUID lead, String origin, String band, Integer score, Instant createdAt) {
        boolean junk = "junk".equals(band);
        admin.sql("""
                        update northstar.leads
                        set origin = :origin, stage = :stage, closed_at = case when :junk then now() end,
                            band = :band, score = :score, created_at = cast(:at as timestamptz)
                        where id = :id""")
                .param("origin", origin)
                .param("stage", junk ? "junk" : "qualifying")
                .param("junk", junk)
                .param("band", band)
                .param("score", score)
                .param("at", createdAt.toString())
                .param("id", lead)
                .update();
    }

    /** An outbound text in the conversation, by a member (sender_type staff) or the AI (member null). */
    private void message(UUID tenant, UUID conversation, UUID member, String status, Instant at) {
        admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, sender_membership_id,
                           provider_message_id, type, body, status, created_at)
                        values (:t, :c, 'out', :sender, :member, :wamid, 'text', 'Test member words', :status,
                                cast(:at as timestamptz))""")
                .param("t", tenant)
                .param("c", conversation)
                .param("sender", member == null ? "ai" : "staff")
                .param("member", member)
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .param("status", status)
                .param("at", at.toString())
                .update();
    }

    private void note(UUID tenant, UUID lead, UUID author, String kind, boolean deleted) {
        admin.sql("""
                        insert into northstar.notes
                          (tenant_id, lead_id, kind, body, author_membership_id, deleted_at, deleted_by_membership_id)
                        values (:t, :lead, :kind, case when :deleted then null else 'Test note words' end, :author,
                                case when :deleted then now() end, case when :deleted then cast(:author as uuid) end)""")
                .param("t", tenant)
                .param("lead", lead)
                .param("kind", kind)
                .param("deleted", deleted)
                .param("author", author)
                .update();
    }

    // The range's counts

    @Test
    void countsTheRangesLeadsByBandAndAveragesTheirScoresBySourceWithCountsAndIdsOnly() {
        Shop shop = shop();
        UUID staff = shop.staff();
        Lead withFields = lead(shop, staff, "direct", "hot", 90, DAY);
        admin.sql("update northstar.leads set service = 'Test wedding film', location = 'Test Bandra' where id = :id")
                .param("id", withFields.id())
                .update();
        lead(shop, staff, "direct", "warm", 60, DAY);
        lead(shop, staff, "direct", "cold", 30, DAY);
        lead(shop, staff, "direct", null, null, DAY);
        lead(shop, staff, "direct", "junk", null, DAY);
        lead(shop, staff, "manual", "hot", 70, DAY);
        lead(shop, staff, "manual", "hot", 70, DAY);
        lead(shop, staff, "manual", "warm", 70, DAY);
        lead(shop, staff, "manual", "warm", 71, DAY);
        Lead deleted = lead(shop, staff, "direct", "hot", 99, DAY);
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted.id())
                .update();
        lead(shop, staff, "direct", "hot", 99, DAY.plusSeconds(86_400));

        MvcTestResult result = get(shop.adminUser(), DASHBOARD + "?from=2026-11-10&to=2026-11-10");
        JsonNode body = json(result, 200);

        assertThat(fields(body)).containsExactly("from", "to", "timezone", "leads", "bands", "sources", "notContacted");
        assertThat(body.get("from").stringValue()).isEqualTo("2026-11-10");
        assertThat(body.get("to").stringValue()).isEqualTo("2026-11-10");
        assertThat(body.get("timezone").stringValue()).isEqualTo("Asia/Kolkata");
        assertThat(body.get("leads").longValue()).isEqualTo(9);
        assertThat(body.get("bands").toString())
                .isEqualTo("{\"hot\":3,\"warm\":3,\"cold\":1,\"junk\":1,\"unscored\":1}");
        assertThat(sources(body))
                .containsExactly("meta_ad|0|0|null", "chat_link|0|0|null", "direct|5|3|60.0", "manual|4|4|70.3");
        assertThat(body(result)).doesNotContain("Test wedding", "Test Bandra", "Test member", "Test note", "+91");
    }

    @Test
    void theRangeIsInTheBusinesssTimezoneWithBothDatesIncluded() {
        Shop shop = shop();
        lead(shop, null, "direct", null, null, Instant.parse("2026-11-30T18:29:59.999999Z")); // 30 Nov, 23:59 IST
        lead(shop, null, "direct", null, null, Instant.parse("2026-11-30T18:30:00Z")); // 1 Dec, 00:00 IST
        lead(shop, null, "direct", null, null, Instant.parse("2026-12-01T18:29:59.999999Z")); // 1 Dec, 23:59 IST
        lead(shop, null, "direct", null, null, Instant.parse("2026-12-01T18:30:00Z")); // 2 Dec, 00:00 IST
        lead(shop, null, "direct", null, null, Instant.parse("2026-12-01T20:00:00Z")); // 2 Dec IST, 1 Dec London

        assertThat(leads(shop.adminUser(), "?from=2026-12-01&to=2026-12-01")).isEqualTo(2);
        assertThat(leads(shop.adminUser(), "?from=2026-11-30&to=2026-12-01")).isEqualTo(3);

        admin.sql("update northstar.tenants set timezone = 'Europe/London' where id = :id")
                .param("id", shop.tenant())
                .update();
        JsonNode london = json(get(shop.adminUser(), DASHBOARD + "?from=2026-12-01&to=2026-12-01"), 200);
        assertThat(london.get("timezone").stringValue()).isEqualTo("Europe/London");
        assertThat(london.get("leads").longValue()).isEqualTo(3);
    }

    @Test
    void withoutDatesTheRangeIsTheLast30DaysTodayIncluded() {
        Shop shop = shop();
        lead(shop, null, "direct", "warm", 55, Instant.now());
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));

        JsonNode both = json(get(shop.adminUser(), DASHBOARD), 200);
        assertThat(both.get("to").stringValue()).isEqualTo(today.toString());
        assertThat(both.get("from").stringValue()).isEqualTo(today.minusDays(29).toString());
        assertThat(both.get("leads").longValue()).isEqualTo(1);

        JsonNode toOnly = json(get(shop.adminUser(), DASHBOARD + "?to=2026-12-01"), 200);
        assertThat(toOnly.get("from").stringValue()).isEqualTo("2026-11-02");
        JsonNode fromOnly = json(get(shop.adminUser(), DASHBOARD + "?from=2026-11-01"), 200);
        assertThat(fromOnly.get("to").stringValue()).isEqualTo(today.toString());
    }

    @Test
    void aDateInAnotherFormOrThatDoesNotExistABackwardRangeOrOneOver366DaysIsRefused() {
        Shop shop = shop();
        for (String query : List.of(
                "?from=2026-12-1",
                "?to=01-12-2026",
                "?from=2026-02-30",
                "?to=2026-12-01T00:00",
                "?from=2026-12-02&to=2026-12-01",
                "?from=2025-11-30&to=2026-12-01")) {
            MvcTestResult refused = get(shop.adminUser(), DASHBOARD + query);
            assertThat(refused).as(query).hasStatus(400);
            assertThat(json(refused).get("code").stringValue()).as(query).isEqualTo("validation_failed");
        }
        assertThat(get(shop.adminUser(), DASHBOARD + "?from=2025-12-01&to=2026-12-01"))
                .as("366 days")
                .hasStatus(200);
    }

    // Hot leads not contacted

    @Test
    void theHotLeadsNotContactedAreThoseNoMemberHasWrittenToNorLoggedACallOnWhateverTheRange() {
        Shop shop = shop();
        UUID tenant = shop.tenant();
        UUID staff = shop.staff();
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        Lead old = hot(shop, staff, Instant.parse("2025-01-01T10:00:00Z"));
        Lead untouched = hot(shop, staff, t);
        Lead written = hot(shop, staff, t.plusSeconds(1));
        message(tenant, written.conversation(), staff, "sent", t.plusSeconds(100));
        Lead neverReached = hot(shop, staff, t.plusSeconds(2));
        message(tenant, neverReached.conversation(), staff, "queued", t.plusSeconds(100));
        message(tenant, neverReached.conversation(), staff, "failed", t.plusSeconds(101));
        Lead writtenBefore = hot(shop, staff, t.plusSeconds(3));
        message(tenant, writtenBefore.conversation(), staff, "delivered", t.plusSeconds(2));
        Lead called = hot(shop, staff, t.plusSeconds(4));
        note(tenant, called.id(), staff, "call", false);
        Lead callDeleted = hot(shop, staff, t.plusSeconds(5));
        note(tenant, callDeleted.id(), staff, "call", true);
        Lead aiOnly = hot(shop, staff, t.plusSeconds(6));
        message(tenant, aiOnly.conversation(), null, "read", t.plusSeconds(100));
        note(tenant, aiOnly.id(), staff, "note", false);
        Lead closed = hot(shop, staff, t.plusSeconds(7));
        admin.sql("update northstar.leads set stage = 'lost', closed_at = now() where id = :id")
                .param("id", closed.id())
                .update();
        Lead deleted = hot(shop, staff, t.plusSeconds(8));
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted.id())
                .update();
        Lead readByAdmin = hot(shop, staff, t.plusSeconds(9));
        message(tenant, readByAdmin.conversation(), shop.adminMembership(), "read", t.plusSeconds(100));
        UUID noConversation = data.lead(tenant, shop.version(), staff);
        set(noConversation, "manual", "hot", 80, t.plusSeconds(10));
        lead(shop, staff, "direct", "warm", 60, t.plusSeconds(11));

        JsonNode notContacted = json(get(shop.adminUser(), DASHBOARD + "?from=2026-01-01&to=2026-01-01"), 200)
                .get("notContacted");

        assertThat(notContacted.get("count").longValue()).isEqualTo(7);
        assertThat(ids(notContacted.get("leadIds")))
                .containsExactly(
                        old.id(),
                        untouched.id(),
                        neverReached.id(),
                        writtenBefore.id(),
                        callDeleted.id(),
                        aiOnly.id(),
                        noConversation);
    }

    @Test
    void everyHotLeadNotContactedIsCountedAndTheFirst50ByCreationAreNamed() {
        Shop shop = shop();
        List<UUID> leads = new ArrayList<>();
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        for (int i = 0; i < 52; i++) {
            UUID lead = data.lead(shop.tenant(), shop.version(), shop.staff());
            set(lead, "direct", "hot", 80, t.plusSeconds(i));
            leads.add(lead);
        }

        JsonNode notContacted = json(get(shop.adminUser(), DASHBOARD), 200).get("notContacted");

        assertThat(notContacted.get("count").longValue()).isEqualTo(52);
        assertThat(ids(notContacted.get("leadIds"))).containsExactlyElementsOf(leads.subList(0, 50));
    }

    // Read only

    @Test
    void theDashboardsTransactionRefusesAWrite() {
        Shop shop = shop();
        Lead lead = lead(shop, shop.staff(), "direct", "warm", 60, DAY);
        TenantContext owner = new TenantContext(shop.tenant(), shop.adminUser(), Role.ADMIN);

        assertThatThrownBy(() -> TenantScope.call(
                        owner,
                        () -> dashboard.inReadOnly(
                                () -> jdbc.sql("update northstar.leads set score = 1 where tenant_id = ? and id = ?")
                                        .param(shop.tenant())
                                        .param(lead.id())
                                        .update())))
                .rootCause()
                .hasMessageContaining("read-only transaction");
        assertThat(admin.sql("select score from northstar.leads where id = :id")
                        .param("id", lead.id())
                        .query(Integer.class)
                        .single())
                .isEqualTo(60);
    }

    // Who sees what

    @Test
    void P11_aStaffMembersDashboardCountsOnlyTheLeadsAssignedToThemNarrowedByRlsAlone() throws Exception {
        Shop shop = shop();
        Lead mineHot = lead(shop, shop.staff(), "direct", "hot", 80, DAY);
        lead(shop, shop.staff(), "manual", "warm", 60, DAY);
        Lead theirsHot = lead(shop, shop.colleague(), "direct", "hot", 90, DAY);
        message(shop.tenant(), theirsHot.conversation(), shop.colleague(), "sent", DAY.plusSeconds(60));
        Lead theirsUnwritten = lead(shop, shop.colleague(), "direct", "hot", 95, DAY.plusSeconds(1));
        lead(shop, null, "direct", "cold", 20, DAY);

        JsonNode mine = json(get(shop.staffUser(), DASHBOARD + "?from=2026-11-10&to=2026-11-10"), 200);
        assertThat(mine.get("leads").longValue()).isEqualTo(2);
        assertThat(mine.get("bands").toString())
                .isEqualTo("{\"hot\":1,\"warm\":1,\"cold\":0,\"junk\":0,\"unscored\":0}");
        assertThat(sources(mine))
                .containsExactly("meta_ad|0|0|null", "chat_link|0|0|null", "direct|1|1|80.0", "manual|1|1|60.0");
        assertThat(ids(mine.get("notContacted").get("leadIds"))).containsExactly(mineHot.id());

        JsonNode all = json(get(shop.adminUser(), DASHBOARD + "?from=2026-11-10&to=2026-11-10"), 200);
        assertThat(all.get("leads").longValue()).isEqualTo(5);
        assertThat(ids(all.get("notContacted").get("leadIds"))).containsExactly(mineHot.id(), theirsUnwritten.id());

        // The queries name no assignee: run as the staff member with app_user's rights, RLS alone narrows them.
        String summary = sql("com.northstar.workflow.internal.LeadScoreReadsService", "SUMMARY");
        String hot = sql("com.northstar.workflow.internal.LeadScoreReadsService", "HOT_WITHOUT_CALL");
        String written = sql("com.northstar.contacts.internal.ContactMessagesService", "MEMBER_MESSAGE_SINCE");
        assertThat(List.of(summary, hot, written)).noneMatch(query -> query.contains("assigned"));
        OffsetDateTime from = OffsetDateTime.ofInstant(DAY.minusSeconds(3600), ZoneOffset.UTC);
        OffsetDateTime until = OffsetDateTime.ofInstant(DAY.plusSeconds(3600), ZoneOffset.UTC);
        long staffLeads = app.as(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                db -> db
                        .sql(summary)
                        .param(shop.tenant())
                        .param(from)
                        .param(until)
                        .param(shop.tenant())
                        .param(from)
                        .param(until)
                        .query((row, n) -> row.getLong("leads"))
                        .list()
                        .stream()
                        .mapToLong(Long::longValue)
                        .sum());
        assertThat(staffLeads).isEqualTo(2);
        List<UUID> staffHot = app.as(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                db -> db.sql(hot)
                        .param(shop.tenant())
                        .param(shop.tenant())
                        .query((row, n) -> row.getObject("id", UUID.class))
                        .list());
        assertThat(staffHot).containsExactly(mineHot.id());
        Set<UUID> seen = TenantScope.call(
                new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF),
                () -> transactions.execute(
                        status -> messages.withMemberMessageSince(Map.of(theirsHot.conversation(), DAY))));
        assertThat(seen)
                .as("a colleague's message is not seen, so their lead is not contacted for me")
                .isEmpty();
    }

    @Test
    void P9_anotherBusinesssLeadsAndMessagesAreNeverCounted() {
        Shop mine = shop();
        Shop theirs = shop();
        lead(mine, mine.staff(), "direct", "warm", 60, DAY);
        Lead theirsHot = lead(theirs, theirs.staff(), "direct", "hot", 90, DAY);
        message(theirs.tenant(), theirsHot.conversation(), theirs.staff(), "sent", DAY.plusSeconds(60));
        lead(theirs, theirs.staff(), "meta_ad", "cold", 10, DAY);

        JsonNode body = json(get(mine.adminUser(), DASHBOARD + "?from=2026-11-10&to=2026-11-10"), 200);

        assertThat(body.get("leads").longValue()).isEqualTo(1);
        assertThat(sources(body))
                .containsExactly("meta_ad|0|0|null", "chat_link|0|0|null", "direct|1|1|60.0", "manual|0|0|null");
        assertThat(body.get("notContacted").get("count").longValue()).isZero();
        Set<UUID> seen = TenantScope.call(
                new TenantContext(mine.tenant(), mine.adminUser(), Role.ADMIN),
                () -> transactions.execute(status ->
                        messages.withMemberMessageSince(Map.of(theirsHot.conversation(), DAY.minusSeconds(60)))));
        assertThat(seen).isEmpty();
    }

    @Test
    void P10_withNoTenantContextNothingIsReadAndAQueryWithoutOneMatchesNothing() throws Exception {
        Shop shop = shop();
        Lead lead = hot(shop, shop.staff(), DAY);
        message(shop.tenant(), lead.conversation(), shop.staff(), "sent", DAY.plusSeconds(60));
        Instant from = DAY.minusSeconds(3600);
        Instant until = DAY.plusSeconds(3600);

        assertThatThrownBy(() -> transactions.execute(status -> reads.summary(from, until)))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.execute(status -> reads.hotLeadsWithoutCall()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.execute(status -> reads.history(lead.id(), null, 10)))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.execute(
                        status -> messages.withMemberMessageSince(Map.of(lead.conversation(), DAY))))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> dashboard.read(null, null)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> SystemScope.call(
                        shop.tenant(), () -> transactions.execute(status -> reads.summary(from, until))))
                .as("the dashboard is the members'")
                .isInstanceOf(IllegalStateException.class);

        String summary = sql("com.northstar.workflow.internal.LeadScoreReadsService", "SUMMARY");
        String hot = sql("com.northstar.workflow.internal.LeadScoreReadsService", "HOT_WITHOUT_CALL");
        String written = sql("com.northstar.contacts.internal.ContactMessagesService", "MEMBER_MESSAGE_SINCE");
        OffsetDateTime start = OffsetDateTime.ofInstant(from, ZoneOffset.UTC);
        OffsetDateTime end = OffsetDateTime.ofInstant(until, ZoneOffset.UTC);
        List<Map<String, Object>> counted = app.withoutContext(db -> db.sql(summary)
                .param(shop.tenant())
                .param(start)
                .param(end)
                .param(shop.tenant())
                .param(start)
                .param(end)
                .query()
                .listOfRows());
        List<Map<String, Object>> hotLeads = app.withoutContext(db ->
                db.sql(hot).param(shop.tenant()).param(shop.tenant()).query().listOfRows());
        List<Map<String, Object>> writtenTo = app.withoutContext(db -> db.sql(written)
                .param(new String[] {lead.conversation().toString()})
                .param(new String[] {DAY.toString()})
                .param(shop.tenant())
                .query()
                .listOfRows());
        assertThat(counted).isEmpty();
        assertThat(hotLeads).isEmpty();
        assertThat(writtenTo).isEmpty();
    }

    // Helpers

    /** A query a service runs, as it runs it (its class and constant are package-private). */
    static String sql(String className, String constant) throws ReflectiveOperationException {
        Field field = Class.forName(className).getDeclaredField(constant);
        field.setAccessible(true);
        return (String) field.get(null);
    }

    private long leads(UUID user, String query) {
        return json(get(user, DASHBOARD + query), 200).get("leads").longValue();
    }

    private static List<String> sources(JsonNode body) {
        List<String> rows = new ArrayList<>();
        for (JsonNode source : body.get("sources")) {
            rows.add(source.get("source").stringValue() + "|"
                    + source.get("leads").longValue() + "|"
                    + source.get("scored").longValue() + "|" + source.get("averageScore"));
        }
        return rows;
    }

    private static List<UUID> ids(JsonNode array) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode id : array) ids.add(UUID.fromString(id.stringValue()));
        return ids;
    }

    private static List<String> fields(JsonNode node) {
        return new ArrayList<>(node.propertyNames());
    }

    private MvcTestResult get(UUID user, String uri) {
        return mvc.get()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, "score-dashboard-api-test")
                .exchange();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).hasStatus(status);
        return json(result);
    }

    private static JsonNode json(MvcTestResult result) {
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
