package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * google_connect_attempts (step 6.2a; data-model.md sections 9, 12, 13 and 14) through app_user with RLS on: a member,
 * admin or staff, sees and writes only the attempts they started, the business's only as an admin, and the system actor
 * all (P11); another tenant's are out of reach (P9) and nothing is without a context (P10); one open attempt per member
 * and calendar and one attempt per state (P1); the database alone sets both lifetimes and status only moves forward; and
 * the column grants, the delete rule and app_admin's lack of access hold.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class GoogleConnectSchemaTests {

    private static final String DENIED = "42501";
    private static final String CHECK = "23514";
    private static final String UNIQUE = "23505";

    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    GoogleConnectSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    /** A business with an admin and two staff members. */
    private record Shop(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Shop(
                owner.tenantId(), owner.userId(), owner.membershipId(), staffUser, staff, colleagueUser, colleague);
    }

    @Test
    void P11_aMemberSeesAndWritesOnlyTheAttemptsTheyStarted() {
        Shop shop = shop();
        UUID staffs = start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), shop.staff());
        UUID admins = start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), shop.adminMembership());
        UUID business = start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), null);

        assertThat(ids(shop.tenant(), shop.staffUser(), "staff")).containsExactly(staffs);
        assertThat(ids(shop.tenant(), shop.colleagueUser(), "staff")).isEmpty();
        assertThat(ids(shop.tenant(), shop.adminUser(), "admin"))
                .as("an admin too sees only their own")
                .containsExactlyInAnyOrder(admins, business);
        assertThat(ids(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system"))
                .containsExactlyInAnyOrder(staffs, admins, business);

        assertThat(sqlState(() -> start(shop.tenant(), shop.colleagueUser(), "staff", shop.staff(), shop.staff())))
                .as("starting as someone else")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), null)))
                .as("staff starting the business's")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), shop.colleague())))
                .as("a colleague's calendar")
                .isEqualTo(CHECK);
        assertThat(update(
                        shop.tenant(),
                        shop.colleagueUser(),
                        "staff",
                        staffs,
                        "status = 'expired', code_verifier = null"))
                .as("a colleague's attempt")
                .isZero();
        assertThat(update(shop.tenant(), shop.adminUser(), "admin", staffs, "status = 'expired', code_verifier = null"))
                .as("an admin and a staff member's attempt")
                .isZero();
        assertThat(update(
                        shop.tenant(), shop.staffUser(), "staff", staffs, "status = 'replaced', code_verifier = null"))
                .isEqualTo(1);

        assertThat(ids(shop.tenant(), shop.adminUser(), "staff"))
                .as("the same member as staff keeps their own, not the business's")
                .containsExactly(admins);
    }

    @Test
    void onlyTheSystemActorDeletes() {
        Shop shop = shop();
        UUID staffs = start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), shop.staff());
        UUID business = start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), null);

        assertThat(delete(shop.tenant(), shop.staffUser(), "staff", staffs)).isZero();
        assertThat(delete(shop.tenant(), shop.adminUser(), "admin", business)).isZero();
        assertThat(delete(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system", staffs))
                .isEqualTo(1);
        assertThat(delete(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system", business))
                .isEqualTo(1);
    }

    @Test
    void P9_anotherTenantsAttemptsAreOutOfReach() {
        Shop ours = shop();
        Shop theirs = shop();
        UUID their = start(theirs.tenant(), theirs.adminUser(), "admin", theirs.adminMembership(), null);

        for (String role : List.of("admin", "system")) {
            UUID user = role.equals("system") ? TenantContext.SYSTEM_USER_ID : ours.adminUser();
            assertThat(app.<Long>as(
                            ours.tenant(),
                            user,
                            role,
                            jdbc -> jdbc.sql("select count(*) from northstar.google_connect_attempts where id = :id")
                                    .param("id", their)
                                    .query(Long.class)
                                    .single()))
                    .as(role)
                    .isZero();
            assertThat(update(ours.tenant(), user, role, their, "status = 'expired', code_verifier = null"))
                    .isZero();
            if (role.equals("system"))
                assertThat(delete(ours.tenant(), user, role, their)).isZero();
        }
        assertThat(sqlState(() -> app.run(
                        ours.tenant(),
                        ours.adminUser(),
                        "admin",
                        jdbc -> insert(jdbc, theirs.tenant(), theirs.adminMembership(), null))))
                .isEqualTo(DENIED);
        assertThat(status(their)).isEqualTo("started");
    }

    @Test
    void P10_withoutAContextNothingIsSeenOrWritten() {
        Shop shop = shop();
        start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), null);

        assertThat(app.<Long>withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.google_connect_attempts")
                        .query(Long.class)
                        .single()))
                .isZero();
        assertThat(sqlState(() -> app.withoutContext(jdbc -> {
                    insert(jdbc, shop.tenant(), shop.adminMembership(), null);
                    return null;
                })))
                .isNotNull();
    }

    @Test
    void P1_oneOpenAttemptPerMemberAndCalendarAndOnePerState() {
        Shop shop = shop();
        UUID first = start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), shop.adminMembership());

        assertThat(sqlState(() -> start(
                        shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), shop.adminMembership())))
                .isEqualTo(UNIQUE);
        start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), null);
        UUID otherAdmin = data.user();
        UUID otherAdmins = data.membership(shop.tenant(), otherAdmin, "admin", "active");
        start(shop.tenant(), otherAdmin, "admin", otherAdmins, null);

        update(shop.tenant(), shop.adminUser(), "admin", first, "status = 'replaced', code_verifier = null");
        start(shop.tenant(), shop.adminUser(), "admin", shop.adminMembership(), shop.adminMembership());

        String hash = sha256Hex(UUID.randomUUID().toString());
        app.run(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                jdbc -> insert(jdbc, shop.tenant(), shop.staff(), shop.staff(), hash));
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.colleagueUser(),
                        "staff",
                        jdbc -> insert(jdbc, shop.tenant(), shop.colleague(), shop.colleague(), hash))))
                .as("a state completes one attempt only")
                .isEqualTo(UNIQUE);
    }

    @Test
    void theDatabaseSetsBothLifetimesAndStatusOnlyMovesForward() {
        Shop shop = shop();
        UUID id = start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), shop.staff());
        assertThat(admin.sql("""
                        select state_expires_at between now() + interval '9 minutes' and now() + interval '10 minutes'
                               and code_expires_at is null
                        from northstar.google_connect_attempts where id = :id""").param("id", id).query(Boolean.class).single()).isTrue();

        assertThat(sqlState(() -> update(shop.tenant(), shop.staffUser(), "staff", id, "status = 'connected'")))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> update(shop.tenant(), shop.staffUser(), "staff", id, "status = 'code_received'")))
                .as("a code to wait")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> update(shop.tenant(), shop.staffUser(), "staff", id, "state_hash = repeat('a', 64)")))
                .as("no grant")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> update(
                        shop.tenant(), shop.staffUser(), "staff", id, "code_expires_at = now() + interval '1 day'")))
                .isEqualTo(DENIED);

        update(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                id,
                "status = 'code_received', authorization_code = '4/0Acode'");
        assertThat(admin.sql("""
                        select code_expires_at between now() + interval '9 minutes' and now() + interval '10 minutes'
                        from northstar.google_connect_attempts where id = :id""").param("id", id).query(Boolean.class).single()).isTrue();
        assertThat(sqlState(() -> update(
                        shop.tenant(),
                        TenantContext.SYSTEM_USER_ID,
                        "system",
                        id,
                        "status = 'started', authorization_code = null")))
                .as("never backwards")
                .isEqualTo(CHECK);
        update(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                id,
                "status = 'exchanging', authorization_code = null, code_verifier = null");
        assertThat(sqlState(() ->
                        update(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system", id, "status = 'connected'")))
                .as("connected names its connection")
                .isEqualTo(CHECK);
        assertThat(sqlState(
                        () -> update(shop.tenant(), TenantContext.SYSTEM_USER_ID, "system", id, "status = 'failed'")))
                .as("failed names its reason")
                .isEqualTo(CHECK);
        update(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                id,
                "status = 'failed', result_code = 'scopes_missing'");
        assertThat(status(id)).isEqualTo("failed");
    }

    @Test
    void aCodeIsRefusedOnceItsStateExpired() {
        Shop shop = shop();
        UUID id = start(shop.tenant(), shop.staffUser(), "staff", shop.staff(), shop.staff());
        admin.sql("do $$ begin set local session_replication_role = replica; update northstar.google_connect_attempts"
                        + " set state_expires_at = state_expires_at - interval '11 minutes' where id = '" + id
                        + "'; end $$")
                .update();

        assertThat(sqlState(() -> update(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        id,
                        "status = 'code_received', authorization_code = '4/0Acode'")))
                .isEqualTo(CHECK);
    }

    @Test
    void aStartIsStartedAndCarriesNoLifetimeOrCodeOfItsOwn() {
        Shop shop = shop();
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("""
                                insert into northstar.google_connect_attempts
                                  (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
                                values (:t, :m, :m, :hash, :verifier, 'code_received')""")
                                .param("t", shop.tenant())
                                .param("m", shop.staff())
                                .param("hash", sha256Hex(UUID.randomUUID().toString()))
                                .param("verifier", verifier())
                                .update())))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("""
                                insert into northstar.google_connect_attempts
                                  (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status,
                                   state_expires_at)
                                values (:t, :m, :m, :hash, :verifier, 'started', now() + interval '1 day')""")
                                .param("t", shop.tenant())
                                .param("m", shop.staff())
                                .param("hash", sha256Hex(UUID.randomUUID().toString()))
                                .param("verifier", verifier())
                                .update())))
                .as("no grant on the lifetime")
                .isEqualTo(DENIED);
        for (String[] bad : new String[][] {{"NOT-A-HASH", verifier()}, {sha256Hex("x"), "short"}}) {
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            shop.staffUser(),
                            "staff",
                            jdbc -> jdbc.sql("""
                                    insert into northstar.google_connect_attempts
                                      (tenant_id, membership_id, target_membership_id, state_hash, code_verifier,
                                       status)
                                    values (:t, :m, :m, :hash, :verifier, 'started')""")
                                    .param("t", shop.tenant())
                                    .param("m", shop.staff())
                                    .param("hash", bad[0])
                                    .param("verifier", bad[1])
                                    .update())))
                    .isEqualTo(CHECK);
        }
    }

    @Test
    void theGrantsAreExactlyWhatTheFlowNeeds() {
        assertThat(admin.sql("""
                        select string_agg(attname, ',' order by attname) from pg_attribute
                        where attrelid = 'northstar.google_connect_attempts'::regclass and attnum > 0
                          and not attisdropped and has_column_privilege('app_user', attrelid, attname, 'UPDATE')""").query(String.class).single())
                .isEqualTo("action_id,authorization_code,code_verifier,connection_id,result_code,status");
        assertThat(admin.sql("""
                        select string_agg(attname, ',' order by attname) from pg_attribute
                        where attrelid = 'northstar.google_connect_attempts'::regclass and attnum > 0
                          and not attisdropped and has_column_privilege('app_user', attrelid, attname, 'INSERT')""").query(String.class).single())
                .isEqualTo("code_verifier,id,membership_id,state_hash,status,target_membership_id,tenant_id");
        assertThat(admin.sql("""
                        select has_table_privilege('app_user', 'northstar.google_connect_attempts', 'DELETE')
                               and not has_table_privilege('app_user', 'northstar.google_connect_attempts', 'TRUNCATE')
                               and not has_table_privilege('app_admin', 'northstar.google_connect_attempts', 'SELECT')
                               and not has_any_column_privilege('app_admin', 'northstar.google_connect_attempts',
                                                                'SELECT')""").query(Boolean.class).single())
                .as("app_user deletes (the sweep, as the system actor); app_admin reads nothing")
                .isTrue();
    }

    private UUID start(UUID tenant, UUID user, String role, UUID membership, UUID target) {
        return app.as(tenant, user, role, jdbc -> insert(jdbc, tenant, membership, target));
    }

    private static UUID insert(JdbcClient jdbc, UUID tenant, UUID membership, UUID target) {
        return insert(
                jdbc, tenant, membership, target, sha256Hex(UUID.randomUUID().toString()));
    }

    private static UUID insert(JdbcClient jdbc, UUID tenant, UUID membership, UUID target, String hash) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into northstar.google_connect_attempts
                          (id, tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
                        values (:id, :t, :m, cast(:target as uuid), :hash, :verifier, 'started')""")
                .param("id", id)
                .param("t", tenant)
                .param("m", membership)
                .param("target", target)
                .param("hash", hash)
                .param("verifier", verifier())
                .update();
        return id;
    }

    private List<UUID> ids(UUID tenant, UUID user, String role) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("select id from northstar.google_connect_attempts")
                        .query(UUID.class)
                        .list());
    }

    private int update(UUID tenant, UUID user, String role, UUID id, String set) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("update northstar.google_connect_attempts set " + set + " where id = :id")
                        .param("id", id)
                        .update());
    }

    private int delete(UUID tenant, UUID user, String role, UUID id) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("delete from northstar.google_connect_attempts where id = :id")
                        .param("id", id)
                        .update());
    }

    private String status(UUID id) {
        return admin.sql("select status from northstar.google_connect_attempts where id = :id")
                .param("id", id)
                .query(String.class)
                .single();
    }

    private static String verifier() {
        return "v" + UUID.randomUUID().toString().replace("-", "") + "0123456789";
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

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
