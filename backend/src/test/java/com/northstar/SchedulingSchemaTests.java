package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The scheduling tables (step 6.1a, data-model.md sections 8, 12 and 13) through app_user with RLS on:
 * {@code calendar_connections}, {@code busy_blocks}, {@code slot_holds}, {@code appointments} and
 * {@code appointment_assignments}. A member is never double-booked, two bookings at once included; staff see only their
 * own rows; no row points at another tenant's; and each table's checks and column grants hold.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SchedulingSchemaTests {

    private static final String DENIED = "42501";
    private static final String CHECK = "23514";
    private static final String UNIQUE = "23505";
    private static final String FOREIGN_KEY = "23503";
    private static final String OVERLAP = "23P01";

    private static final List<String> TABLES =
            List.of("calendar_connections", "busy_blocks", "slot_holds", "appointments", "appointment_assignments");

    /** Ten in the morning in India, on a day far from any other test's. */
    private static final Instant TEN = Instant.parse("2027-03-01T04:30:00Z");

    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    SchedulingSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    /** A business with an admin and two staff members, and a lead of the first staff member's. */
    private record Shop(
            UUID tenant, UUID adminUser, UUID adminMembership, UUID staffUser, UUID staff, UUID colleague, UUID lead) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleague = data.membership(owner.tenantId(), data.user(), "staff", "active");
        return new Shop(
                owner.tenantId(),
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                colleague,
                data.lead(owner.tenantId(), data.workflowVersion(owner.tenantId()), staff));
    }

    // Double-booking

    @Test
    void aMembersActiveAppointmentsNeverOverlapButMayTouch() {
        Shop shop = shop();
        UUID first = appointment(shop, shop.staff(), TEN, hours(2));

        for (long[] slot : new long[][] {{0, 120}, {30, 30}, {-60, 61}, {119, 60}, {-60, 240}}) {
            assertThat(sqlState(() -> appointment(shop, shop.staff(), minutes(slot[0]), Duration.ofMinutes(slot[1]))))
                    .as("%d minutes after the start, for %d", slot[0], slot[1])
                    .isEqualTo(OVERLAP);
        }
        assertThat(sqlState(() -> appointment(shop, shop.staff(), minutes(120), hours(1))))
                .as("starting as it ends")
                .isNull();
        assertThat(sqlState(() -> appointment(shop, shop.staff(), minutes(-60), hours(1))))
                .as("ending as it starts")
                .isNull();
        assertThat(sqlState(() -> appointment(shop, shop.colleague(), TEN, hours(2))))
                .as("another member at the same time")
                .isNull();

        update(shop, "appointments", first, "status = 'in_progress'");
        assertThat(sqlState(() -> appointment(shop, shop.staff(), TEN, hours(1))))
                .as("one in progress still counts")
                .isEqualTo(OVERLAP);
        update(shop, "appointments", first, "status = 'cancelled', cancelled_at = now()");
        UUID replacement = appointment(shop, shop.staff(), TEN, hours(2));
        assertThat(sqlState(() -> update(shop, "appointments", first, "status = 'scheduled', cancelled_at = null")))
                .as("a cancelled one frees its time, and cannot come back into it")
                .isEqualTo(OVERLAP);
        assertThat(sqlState(() -> update(shop, "appointments", replacement, "starts_at = starts_at - interval '1 h'")))
                .as("moving one into another")
                .isEqualTo(OVERLAP);
    }

    @Test
    void aReassignmentIntoABusyTimeIsRefused() {
        Shop shop = shop();
        UUID mine = appointment(shop, shop.staff(), TEN, hours(2));
        appointment(shop, shop.colleague(), minutes(60), hours(2));

        assertThat(sqlState(() ->
                        update(shop, "appointments", mine, "assigned_membership_id = '" + shop.colleague() + "'")))
                .isEqualTo(OVERLAP);
    }

    @Test
    void aMembersHeldSlotsNeverOverlapUntilReleasedOrConverted() {
        Shop shop = shop();
        UUID held = hold(shop, shop.staff(), TEN, hours(2), "now() + interval '1 day'");

        assertThat(sqlState(() -> hold(shop, shop.staff(), minutes(60), hours(2), "now() + interval '1 day'")))
                .isEqualTo(OVERLAP);
        assertThat(sqlState(() -> hold(shop, shop.staff(), minutes(120), hours(1), "now() + interval '1 day'")))
                .as("back to back")
                .isNull();
        assertThat(sqlState(() -> hold(shop, shop.colleague(), TEN, hours(2), "now() + interval '1 day'")))
                .as("another member")
                .isNull();

        update(shop, "slot_holds", held, "expires_at = now() - interval '1 minute'");
        assertThat(sqlState(() -> hold(shop, shop.staff(), TEN, hours(1), "now() + interval '1 day'")))
                .as("an expired hold still excludes others until it is released")
                .isEqualTo(OVERLAP);
        update(shop, "slot_holds", held, "status = 'released'");
        UUID next = hold(shop, shop.staff(), TEN, hours(2), "now() + interval '1 day'");
        update(shop, "slot_holds", next, "status = 'converted'");
        assertThat(sqlState(() -> hold(shop, shop.staff(), TEN, hours(2), "now() + interval '1 day'")))
                .as("a converted hold frees the hold's time")
                .isNull();
    }

    @Test
    void twoBookingsOfOneSlotAtOnceLeaveOne() throws Exception {
        Shop shop = shop();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            // The first booking stays open until the second is waiting for it, then commits.
            Future<String> second = app.as(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system", jdbc -> {
                insertAppointment(jdbc, shop, shop.staff(), TEN, hours(2));
                Future<String> waiting =
                        other.submit(() -> sqlState(() -> appointment(shop, shop.staff(), minutes(30), hours(1))));
                awaitBlockedInsert();
                assertThat(waiting.isDone()).as("the second booking waits").isFalse();
                return waiting;
            });

            assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(OVERLAP);
            assertThat(admin.sql("select count(*) from northstar.appointments where assigned_membership_id = :m")
                            .param("m", shop.staff())
                            .query(Long.class)
                            .single())
                    .isOne();
        } finally {
            other.shutdownNow();
        }
    }

    // Duplicates

    @Test
    void P1_oneConnectionPerOwnerAndOneRowPerBusyTime() {
        Shop shop = shop();

        connection(shop, shop.staff(), data.credential(shop.tenant()));
        assertThat(sqlState(() -> connection(shop, shop.staff(), data.credential(shop.tenant()))))
                .as("a second connection of one member")
                .isEqualTo(UNIQUE);
        UUID businessCredential = data.credential(shop.tenant());
        connection(shop, null, businessCredential);
        assertThat(sqlState(() -> connection(shop, null, data.credential(shop.tenant()))))
                .as("a second connection of the business")
                .isEqualTo(UNIQUE);
        assertThat(sqlState(() -> connection(shop, shop.colleague(), businessCredential)))
                .as("two connections on one credential")
                .isEqualTo(UNIQUE);

        busy(shop, shop.staff(), "system", TenantContext.SYSTEM_USER_ID);
        assertThat(sqlState(() -> busy(shop, shop.staff(), "system", TenantContext.SYSTEM_USER_ID)))
                .as("one busy time stored by two syncs")
                .isEqualTo(UNIQUE);
    }

    // Isolation

    @Test
    void P11_staffSeeOnlyTheirOwnScheduleAndAdminsAll() {
        Shop shop = shop();
        Map<String, UUID> mine = everything(shop, shop.staff());
        Map<String, UUID> colleagues = everything(shop, shop.colleague());
        connection(shop, null, data.credential(shop.tenant()));

        for (String table : TABLES) {
            assertThat(ids(shop, shop.staffUser(), "staff", table))
                    .as(table + " for a staff member (never the business's own connection)")
                    .containsExactly(mine.get(table));
            assertThat(ids(shop, shop.adminUser(), "admin", table))
                    .as(table + " for an admin")
                    .contains(mine.get(table), colleagues.get(table));
            assertThat(ids(shop, TenantContext.SYSTEM_USER_ID, "system", table))
                    .as(table + " for the system actor")
                    .contains(mine.get(table), colleagues.get(table));
            for (String role : List.of("", "webhook")) {
                assertThat(ids(shop, shop.staffUser(), role, table))
                        .as(table + " for role '" + role + "'")
                        .isEmpty();
            }
        }
        admin.sql("update northstar.memberships set status = 'deactivated' where id = :id")
                .param("id", shop.staff())
                .update();
        for (String table : TABLES) {
            assertThat(ids(shop, shop.staffUser(), "staff", table))
                    .as(table + " for a deactivated member")
                    .isEmpty();
        }
    }

    @Test
    void P11_staffChangeNothingOfAColleaguesAndHandNothingOver() {
        Shop shop = shop();
        Map<String, UUID> mine = everything(shop, shop.staff());
        Map<String, UUID> colleagues = everything(shop, shop.colleague());

        assertThat(updateAs(shop, shop.staffUser(), "staff", "appointments", colleagues, "version = version + 1"))
                .isZero();
        assertThat(updateAs(shop, shop.staffUser(), "staff", "slot_holds", colleagues, "status = 'released'"))
                .isZero();
        assertThat(updateAs(
                        shop, shop.staffUser(), "staff", "calendar_connections", colleagues, "last_synced_at = now()"))
                .isZero();
        assertThat(sqlState(() -> updateAs(
                        shop,
                        shop.staffUser(),
                        "staff",
                        "appointments",
                        mine,
                        "assigned_membership_id = '" + shop.colleague() + "'")))
                .as("handing their own appointment to a colleague")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> app.as(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> insertAppointment(jdbc, shop, shop.colleague(), minutes(6000), hours(1)))))
                .as("booking a colleague")
                .isEqualTo(DENIED);
        assertThat(updateAs(shop, shop.staffUser(), "staff", "appointments", mine, "version = version + 1"))
                .as("their own")
                .isOne();
    }

    @Test
    void P9_noRowPointsAtAnotherTenantsRecord() {
        Shop shop = shop();
        Shop other = shop();
        UUID appointment = appointment(shop, shop.staff(), TEN, hours(1));
        UUID othersAppointment = appointment(other, other.staff(), TEN, hours(1));

        assertThat(sqlState(() -> connection(shop, other.staff(), data.credential(shop.tenant()))))
                .as("a connection's member")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> connection(shop, shop.staff(), data.credential(other.tenant()))))
                .as("a connection's credential")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> busy(shop, other.staff(), "system", TenantContext.SYSTEM_USER_ID)))
                .as("a busy time's member")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> hold(shop, other.staff(), TEN, hours(1), "now()")))
                .as("a hold's member")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> hold(withLead(shop, other.lead()), shop.staff(), TEN, hours(1), "now()")))
                .as("a hold's lead")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> appointment(shop, other.staff(), minutes(600), hours(1))))
                .as("an appointment's member")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> appointment(withLead(shop, other.lead()), shop.staff(), minutes(600), hours(1))))
                .as("an appointment's lead")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> assign(shop, othersAppointment, null, shop.staff(), null)))
                .as("an assignment's appointment")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> assign(shop, appointment, null, other.staff(), null)))
                .as("an assignment's new member")
                .isEqualTo(FOREIGN_KEY);
        assertThat(sqlState(() -> assign(shop, appointment, other.staff(), shop.staff(), null)))
                .as("an assignment's previous member")
                .isEqualTo(FOREIGN_KEY);
    }

    @Test
    void P10_withoutATenantNothingIsVisible() {
        Shop shop = shop();
        everything(shop, shop.staff());

        for (String table : TABLES) {
            long visible = app.withoutContext(jdbc -> jdbc.sql("select count(*) from northstar." + table)
                    .query(Long.class)
                    .single());
            assertThat(visible).as(table).isZero();
        }
    }

    // Checks and grants

    @Test
    void aConnectionHasACredentialUnlessDisconnectedAndACodeWithItsTime() {
        Shop shop = shop();
        UUID connection = connection(shop, shop.staff(), data.credential(shop.tenant()));

        for (String change : List.of(
                "status = 'paused'",
                "credential_id = null",
                "status = 'error', credential_id = null",
                "last_error_code = 'invalid_grant'",
                "last_error_at = now()",
                "last_error_code = 'Token has been revoked', last_error_at = now()",
                "google_calendar_id = ''")) {
            assertThat(sqlState(() -> update(shop, "calendar_connections", connection, change)))
                    .as(change)
                    .isEqualTo(CHECK);
        }
        for (String change : List.of(
                "status = 'error', last_error_code = 'invalid_grant', last_error_at = now()",
                "google_calendar_id = 'northstar@group.calendar.google.com', last_synced_at = now()",
                "status = 'disconnected', credential_id = null")) {
            assertThat(sqlState(() -> update(shop, "calendar_connections", connection, change)))
                    .as(change)
                    .isNull();
        }
        for (String change : List.of("membership_id = null", "tenant_id = tenant_id", "created_at = now()")) {
            assertThat(sqlState(() -> update(shop, "calendar_connections", connection, change)))
                    .as(change)
                    .isEqualTo(DENIED);
        }
        assertNeverDeleted(shop, "calendar_connections");
    }

    @Test
    void onlyTheSystemActorWritesBusyTimesAndNeverRewritesOne() {
        Shop shop = shop();

        assertThat(sqlState(() -> busy(shop, shop.staff(), "staff", shop.staffUser())))
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> busy(shop, shop.staff(), "admin", shop.adminUser())))
                .isEqualTo(DENIED);
        UUID block = busy(shop, shop.staff(), "system", TenantContext.SYSTEM_USER_ID);
        assertThat(sqlState(() -> update(shop, "busy_blocks", block, "ends_at = ends_at + interval '1 hour'")))
                .isEqualTo(DENIED);
        assertThat(delete(shop, shop.staffUser(), "staff", "busy_blocks")).isZero();
        assertThat(delete(shop, shop.adminUser(), "admin", "busy_blocks")).isZero();
        assertThat(delete(shop, TenantContext.SYSTEM_USER_ID, "system", "busy_blocks"))
                .as("a sync replaces a member's rows")
                .isOne();
    }

    @Test
    void busyTimesHoldNothingOfTheEventItself() {
        assertThat(admin.sql("""
                                select attname from pg_attribute
                                where attrelid = 'northstar.busy_blocks'::regclass and attnum > 0
                                  and not attisdropped""").query(String.class).list())
                .containsExactlyInAnyOrder(
                        "id", "tenant_id", "membership_id", "starts_at", "ends_at", "source", "synced_at");
    }

    @Test
    void timesEndAfterTheyStart() {
        Shop shop = shop();

        assertThat(sqlState(() -> appointment(shop, shop.staff(), TEN, Duration.ZERO)))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> hold(shop, shop.staff(), TEN, Duration.ZERO, "now()")))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> admin.sql("""
                                insert into northstar.busy_blocks (tenant_id, membership_id, starts_at, ends_at, source)
                                values (:t, :m, now(), now(), 'google')""")
                        .param("t", shop.tenant())
                        .param("m", shop.staff())
                        .update()))
                .isEqualTo(CHECK);
    }

    @Test
    void aHoldKeepsItsLeadMemberAndTime() {
        Shop shop = shop();
        UUID hold = hold(shop, shop.staff(), TEN, hours(1), "now() + interval '1 day'");

        assertThat(sqlState(() -> update(shop, "slot_holds", hold, "status = 'expired'")))
                .isEqualTo(CHECK);
        for (String change : List.of(
                "lead_id = lead_id", "membership_id = membership_id", "starts_at = starts_at", "ends_at = ends_at")) {
            assertThat(sqlState(() -> update(shop, "slot_holds", hold, change)))
                    .as(change)
                    .isEqualTo(DENIED);
        }
        assertThat(sqlState(() -> update(
                        shop,
                        "slot_holds",
                        hold,
                        "expires_at = expires_at + interval '1 day', payment_id = gen_random_uuid()")))
                .as("extended, for a payment")
                .isNull();
        assertNeverDeleted(shop, "slot_holds");
    }

    @Test
    void anAppointmentsStatusFlagAndGrantsAreChecked() {
        Shop shop = shop();
        UUID appointment = appointment(shop, shop.staff(), TEN, hours(1));

        for (String change : List.of(
                "status = 'booked'",
                "status = 'cancelled'",
                "cancelled_at = now()",
                "flagged_at = now()",
                "flag_reason = 'staff_on_leave'",
                "flagged_at = now(), flag_reason = 'other'",
                "google_event_ids = '[]'")) {
            assertThat(sqlState(() -> update(shop, "appointments", appointment, change)))
                    .as(change)
                    .isEqualTo(CHECK);
        }
        for (String reason : List.of("staff_on_leave", "staff_deactivated", "calendar_conflict")) {
            assertThat(sqlState(() -> update(
                            shop, "appointments", appointment, "flagged_at = now(), flag_reason = '" + reason + "'")))
                    .as(reason)
                    .isNull();
        }
        for (String change : List.of("lead_id = lead_id", "kind = 'call'", "created_at = now()")) {
            assertThat(sqlState(() -> update(shop, "appointments", appointment, change)))
                    .as(change)
                    .isEqualTo(DENIED);
        }
        assertNeverDeleted(shop, "appointments");
    }

    @Test
    void anAssignmentIsWrittenOnceByTheSystemOrAnAdminAsThemselves() {
        Shop shop = shop();
        UUID appointment = appointment(shop, shop.staff(), TEN, hours(1));

        UUID row = assign(shop, appointment, null, shop.staff(), null);
        assertThat(sqlState(() -> assign(shop, appointment, shop.staff(), shop.colleague(), shop.adminMembership())))
                .as("the system actor in an admin's name")
                .isEqualTo(DENIED);
        assertThat(sqlState(() ->
                        assignAs(shop, shop.adminUser(), "admin", appointment, shop.staff(), shop.colleague(), null)))
                .as("an admin as nobody")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> assignAs(
                        shop, shop.staffUser(), "staff", appointment, shop.staff(), shop.colleague(), shop.staff())))
                .as("a staff member reassigning their own")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> assignAs(
                        shop,
                        shop.adminUser(),
                        "admin",
                        appointment,
                        shop.staff(),
                        shop.colleague(),
                        shop.adminMembership())))
                .isNull();
        assertThat(sqlState(() -> assign(shop, appointment, shop.staff(), shop.staff(), null)))
                .as("to the member who has it")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> update(shop, "appointment_assignments", row, "reason = 'other'")))
                .isEqualTo(DENIED);
        assertNeverDeleted(shop, "appointment_assignments");
    }

    // Helpers

    private static Duration hours(long hours) {
        return Duration.ofHours(hours);
    }

    /** This many minutes after {@link #TEN}. */
    private static Instant minutes(long minutes) {
        return TEN.plus(Duration.ofMinutes(minutes));
    }

    private static Shop withLead(Shop shop, UUID lead) {
        return new Shop(
                shop.tenant(),
                shop.adminUser(),
                shop.adminMembership(),
                shop.staffUser(),
                shop.staff(),
                shop.colleague(),
                lead);
    }

    /** A row of every table for the member, by table name. */
    private Map<String, UUID> everything(Shop shop, UUID member) {
        UUID appointment = appointment(shop, member, TEN, hours(1));
        return Map.of(
                "calendar_connections", connection(shop, member, data.credential(shop.tenant())),
                "busy_blocks", busy(shop, member, "system", TenantContext.SYSTEM_USER_ID),
                "slot_holds", hold(shop, member, TEN, hours(1), "now() + interval '1 day'"),
                "appointments", appointment,
                "appointment_assignments", assign(shop, appointment, null, member, null));
    }

    private UUID connection(Shop shop, UUID member, UUID credential) {
        return app.as(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> jdbc.sql("""
                                insert into northstar.calendar_connections
                                  (tenant_id, membership_id, credential_id, status)
                                values (:t, :m, :c, 'connected') returning id""")
                        .param("t", shop.tenant())
                        .param("m", member)
                        .param("c", credential)
                        .query(UUID.class)
                        .single());
    }

    /** An hour from {@link #TEN}. */
    private UUID busy(Shop shop, UUID member, String role, UUID user) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                insert into northstar.busy_blocks (tenant_id, membership_id, starts_at, ends_at, source)
                                values (:t, :m, :start, :end, 'google') returning id""")
                        .param("t", shop.tenant())
                        .param("m", member)
                        .param("start", TEN.atOffset(ZoneOffset.UTC))
                        .param("end", minutes(60).atOffset(ZoneOffset.UTC))
                        .query(UUID.class)
                        .single());
    }

    /** A hold written by the system actor; expiresAt is SQL. */
    private UUID hold(Shop shop, UUID member, Instant start, Duration length, String expiresAt) {
        return app.as(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> jdbc.sql("""
                                insert into northstar.slot_holds
                                  (tenant_id, lead_id, membership_id, starts_at, ends_at, expires_at)
                                values (:t, :lead, :m, :start, :end, """ + " " + expiresAt + ") returning id")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("m", member)
                        .param("start", start.atOffset(ZoneOffset.UTC))
                        .param("end", start.plus(length).atOffset(ZoneOffset.UTC))
                        .query(UUID.class)
                        .single());
    }

    /** A job written by the system actor. */
    private UUID appointment(Shop shop, UUID member, Instant start, Duration length) {
        return app.as(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> insertAppointment(jdbc, shop, member, start, length));
    }

    private static UUID insertAppointment(JdbcClient jdbc, Shop shop, UUID member, Instant start, Duration length) {
        return jdbc.sql("""
                        insert into northstar.appointments
                          (tenant_id, lead_id, kind, starts_at, ends_at, assigned_membership_id)
                        values (:t, :lead, 'job', :start, :end, :m) returning id""")
                .param("t", shop.tenant())
                .param("lead", shop.lead())
                .param("start", start.atOffset(ZoneOffset.UTC))
                .param("end", start.plus(length).atOffset(ZoneOffset.UTC))
                .param("m", member)
                .query(UUID.class)
                .single();
    }

    private UUID assign(Shop shop, UUID appointment, UUID from, UUID to, UUID changedBy) {
        return assignAs(shop, TenantContext.SYSTEM_USER_ID, "system", appointment, from, to, changedBy);
    }

    private UUID assignAs(Shop shop, UUID user, String role, UUID appointment, UUID from, UUID to, UUID changedBy) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                insert into northstar.appointment_assignments
                                  (tenant_id, appointment_id, from_membership_id, to_membership_id, reason, changed_by)
                                values (:t, :a, :from, :to, 'auto_assigned', :by) returning id""")
                        .param("t", shop.tenant())
                        .param("a", appointment)
                        .param("from", from)
                        .param("to", to)
                        .param("by", changedBy)
                        .query(UUID.class)
                        .single());
    }

    /** Updates one row as the system actor. */
    private void update(Shop shop, String table, UUID id, String change) {
        assertThat(updateAs(shop, TenantContext.SYSTEM_USER_ID, "system", table, Map.of(table, id), change))
                .isOne();
    }

    private int updateAs(Shop shop, UUID user, String role, String table, Map<String, UUID> rows, String change) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("update northstar." + table + " set " + change + " where id = :id")
                        .param("id", rows.get(table))
                        .update());
    }

    private int delete(Shop shop, UUID user, String role, String table) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("delete from northstar." + table).update());
    }

    private void assertNeverDeleted(Shop shop, String table) {
        assertThat(sqlState(() -> delete(shop, TenantContext.SYSTEM_USER_ID, "system", table)))
                .as(table + " is never deleted")
                .isEqualTo(DENIED);
    }

    private List<UUID> ids(Shop shop, UUID user, String role, String table) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("select id from northstar." + table)
                        .query(UUID.class)
                        .list());
    }

    /** Waits up to 20 seconds until another booking is waiting on a lock. */
    private void awaitBlockedInsert() {
        Instant giveUp = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(giveUp)) {
            boolean blocked = admin.sql("""
                            select exists (select from pg_stat_activity
                                           where usename = 'app_user' and wait_event_type = 'Lock'
                                             and query like '%insert into northstar.appointments%')""").query(Boolean.class).single();
            if (blocked) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("The second booking never waited for the first");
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
