package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A returning contact's lead in the database (step 3.10, W2; data-model.md sections 6 and 12; workflow-spec.md section
 * 3), through app_user with RLS on: the trigger {@code leads_mark_returning} marks every new lead from the contact's
 * earlier lead that closed most recently (Lost, Junk or Cancelled; deleted leads aside), whoever inserts it and whatever
 * the insert gave, a staff member included though they cannot see that lead (P11); the mark never changes through
 * app_user (NSL03) and always names the same contact's lead; the trigger function is SECURITY DEFINER, pins its
 * search_path and is executable by no role; another business's leads never count (P9); contacts.is_repeat_customer is
 * gone.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ReturningContactsSchemaTests {

    private static final String NSL03 = "NSL03";
    private static final String FOREIGN_KEY = "23503";
    private static final String DENIED = "42501";

    private final JdbcClient admin;
    private final PostgresAdmin postgres;
    private final AppUserDatabase app;
    private final TestData data;

    ReturningContactsSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.postgres = postgres;
        this.app = app;
        this.data = new TestData(postgres);
    }

    /** A business with an admin, two staff members and a published version. */
    private record Shop(
            UUID tenant, TestData.Member owner, UUID staffUser, UUID staff, UUID otherStaff, UUID version) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID otherStaff = data.membership(owner.tenantId(), data.user(), "staff", "active");
        return new Shop(owner.tenantId(), owner, staffUser, staff, otherStaff, data.workflowVersion(owner.tenantId()));
    }

    // Which lead marks it

    @Test
    void W2_aNewLeadIsMarkedFromItsContactsLatestClosedLeadWhenItIsLostJunkOrCancelled() {
        for (String closing : List.of("lost", "junk", "cancelled")) {
            Shop shop = shop();
            UUID contact = data.contact(shop.tenant());
            UUID earlier = closed(shop, contact, closing, 1);

            UUID fresh = insertAs(shop, shop.owner().userId(), "admin", contact, shop.staff());

            assertThat(returningFrom(fresh)).as(closing).isEqualTo(earlier);
        }
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        closed(shop, contact, "completed", 1);
        assertThat(returningFrom(insertAs(shop, shop.owner().userId(), "admin", contact, null)))
                .as("a Completed customer is a repeat customer, not a returning one")
                .isNull();
        UUID first = data.contact(shop.tenant());
        assertThat(returningFrom(insertAs(shop, shop.owner().userId(), "admin", first, null)))
                .as("a contact with no earlier lead")
                .isNull();
    }

    @Test
    void W2_theLeadClosedMostRecentlyDecidesAndADeletedOneNeverCounts() {
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        closed(shop, contact, "lost", 3);
        closed(shop, contact, "completed", 2);
        assertThat(returningFrom(insertAs(shop, TenantContext.SYSTEM_USER_ID, "system", contact, null)))
                .as("Lost, then Completed: a repeat customer")
                .isNull();

        Shop again = shop();
        UUID returning = data.contact(again.tenant());
        closed(again, returning, "completed", 3);
        UUID lost = closed(again, returning, "lost", 2);
        UUID deleted = closed(again, returning, "completed", 1);
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted)
                .update();
        assertThat(returningFrom(insertAs(again, TenantContext.SYSTEM_USER_ID, "system", returning, null)))
                .as("Completed, then Lost, then a deleted lead: the Lost one")
                .isEqualTo(lost);
    }

    @Test
    void W2_theTriggerSetsTheMarkWhateverTheInsertGave() {
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        UUID completed = closed(shop, contact, "completed", 1);
        UUID returning = data.contact(shop.tenant());
        UUID lost = closed(shop, returning, "lost", 1);

        UUID notMarked = app.as(
                shop.tenant(), shop.owner().userId(), "admin", jdbc -> insert(jdbc, shop, contact, null, completed));
        UUID marked = app.as(
                shop.tenant(), shop.owner().userId(), "admin", jdbc -> insert(jdbc, shop, returning, null, null));

        assertThat(returningFrom(notMarked))
                .as("a mark the insert gave is cleared")
                .isNull();
        assertThat(returningFrom(marked)).isEqualTo(lost);
    }

    // P11: a staff member's manual lead

    @Test
    void P11_aStaffMembersLeadIsMarkedFromALeadTheyCannotSeeWhichStaysOutOfTheirReach() {
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        UUID theirs = closed(shop, contact, "junk", 1, shop.otherStaff());

        UUID fresh = insertAs(shop, shop.staffUser(), "staff", contact, shop.staff());

        assertThat(returningFrom(fresh))
                .as("marked though RLS hides the earlier lead from them")
                .isEqualTo(theirs);
        List<UUID> visible = app.as(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                jdbc -> jdbc.sql("select id from northstar.leads where contact_id = :c")
                        .param("c", contact)
                        .query(UUID.class)
                        .list());
        assertThat(visible).as("the earlier lead stays another member's").containsExactly(fresh);
    }

    // NSL03

    @Test
    void theMarkNeverChangesThroughTheAppAndOnlyEverNamesTheSameContactsLead() {
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        UUID earlier = closed(shop, contact, "lost", 1);
        UUID fresh = insertAs(shop, TenantContext.SYSTEM_USER_ID, "system", contact, shop.staff());
        UUID stranger = data.contact(shop.tenant());
        UUID strangers = closed(shop, stranger, "lost", 1);

        for (String[] who : List.of(
                new String[] {shop.owner().userId().toString(), "admin"},
                new String[] {shop.staffUser().toString(), "staff"},
                new String[] {TenantContext.SYSTEM_USER_ID.toString(), "system"})) {
            assertThat(sqlState(() -> app.as(
                            shop.tenant(),
                            UUID.fromString(who[0]),
                            who[1],
                            jdbc -> jdbc.sql("update northstar.leads set returning_from_lead_id = null where id = :id")
                                    .param("id", fresh)
                                    .update())))
                    .as("%s cannot clear it", who[1])
                    .isEqualTo(NSL03);
        }
        assertThat(returningFrom(fresh)).isEqualTo(earlier);

        postgres.rolledBack(jdbc -> {
            jdbc.sql("set local role migrator").update();
            assertThat(jdbc.sql("update northstar.leads set returning_from_lead_id = null where id = :id")
                            .param("id", fresh)
                            .update())
                    .as("an operator's own login may correct it")
                    .isOne();
        });
        assertThat(sqlState(() -> postgres.rolledBack(jdbc -> {
                    jdbc.sql("update northstar.leads set returning_from_lead_id = :other where id = :id")
                            .param("other", strangers)
                            .param("id", fresh)
                            .update();
                })))
                .as("never another contact's lead")
                .isEqualTo(FOREIGN_KEY);
    }

    // The trigger function

    @Test
    void theTriggerFunctionIsADefinerOwnedByMigratorWithItsSearchPathPinnedThatNoRoleMayCall() {
        assertThat(admin.sql("""
                        select pg_get_userbyid(p.proowner) || ',' || p.prosecdef || ',' || array_to_string(p.proconfig, ';')
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'mark_returning_lead'""").query(String.class).single())
                .isEqualTo("migrator,true,search_path=pg_catalog, pg_temp");
        for (String role : List.of("app_user", "app_admin", "anon", "authenticated", "public")) {
            assertThat(admin.sql("select has_function_privilege(:role, 'northstar.mark_returning_lead()', 'EXECUTE')")
                            .param("role", role)
                            .query(Boolean.class)
                            .single())
                    .as(role)
                    .isFalse();
        }
        Shop shop = shop();
        assertThat(sqlState(() -> app.as(
                        shop.tenant(),
                        shop.owner().userId(),
                        "admin",
                        jdbc -> jdbc.sql("select northstar.mark_returning_lead()")
                                .query(String.class)
                                .list())))
                .as("not callable by the app")
                .isEqualTo(DENIED);
        assertThat(admin.sql("""
                        select tgname || ',' || (tgtype & 4 = 4) || ',' || (tgtype & 16 = 16) || ',' || (tgtype & 2 = 2)
                        from pg_trigger
                        where tgrelid = 'northstar.leads'::regclass and tgfoid = 'northstar.mark_returning_lead'::regproc""").query(String.class).single())
                .as("a before-insert row trigger only: inserts, not updates")
                .isEqualTo("leads_mark_returning,true,false,true");
    }

    // P9

    @Test
    void P9_anotherBusinesssLeadsNeverMarkALead() {
        Shop shop = shop();
        Shop other = shop();
        UUID contact = data.contact(shop.tenant(), "+919876500001", "Asha");
        UUID theirContact = data.contact(other.tenant(), "+919876500001", "Asha");
        closed(other, theirContact, "lost", 1);

        UUID fresh = insertAs(shop, TenantContext.SYSTEM_USER_ID, "system", contact, null);

        assertThat(returningFrom(fresh))
                .as("the same phone number in another business is another contact")
                .isNull();
    }

    @Test
    void contactsNoLongerHaveAnIsRepeatCustomerColumn() {
        assertThat(admin.sql("""
                        select count(*) from information_schema.columns
                        where table_schema = 'northstar' and table_name = 'contacts' and column_name = 'is_repeat_customer'""").query(Integer.class).single()).isZero();
    }

    // Helpers

    /** A closed lead of the contact, closed this many hours ago, assigned to the shop's staff member unless named. */
    private UUID closed(Shop shop, UUID contact, String stage, int hoursAgo) {
        return closed(shop, contact, stage, hoursAgo, shop.staff());
    }

    private UUID closed(Shop shop, UUID contact, String stage, int hoursAgo, UUID assignee) {
        Instant at = Instant.now().minus(hoursAgo, ChronoUnit.HOURS);
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, assigned_membership_id, created_at,
                           closed_at)
                        values (:t, :contact, :version, :stage, 'direct', :assignee, :at, :at)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("version", shop.version())
                .param("stage", stage)
                .param("assignee", assignee)
                .param("at", java.sql.Timestamp.from(at))
                .query(UUID.class)
                .single();
        return lead;
    }

    private UUID insertAs(Shop shop, UUID user, String role, UUID contact, UUID assignee) {
        return app.as(shop.tenant(), user, role, jdbc -> insert(jdbc, shop, contact, assignee, null));
    }

    private static UUID insert(JdbcClient jdbc, Shop shop, UUID contact, UUID assignee, UUID returningFrom) {
        return jdbc.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, assigned_membership_id,
                           returning_from_lead_id)
                        values (:t, :contact, :version, 'new', 'manual', :assignee, :from)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("version", shop.version())
                .param("assignee", assignee)
                .param("from", returningFrom)
                .query(UUID.class)
                .single();
    }

    private UUID returningFrom(UUID lead) {
        return admin.sql("select returning_from_lead_id from northstar.leads where id = :id")
                .param("id", lead)
                .query((row, n) -> row.getObject(1, UUID.class))
                .list()
                .getFirst();
    }

    /** The SQLSTATE the work failed with, or null when it succeeded. */
    private static String sqlState(Runnable work) {
        try {
            work.run();
            return null;
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause != null && !(cause instanceof SQLException)) cause = cause.getCause();
            assertThat(cause).as("a database refusal").isNotNull();
            return ((SQLException) cause).getSQLState();
        }
    }
}
