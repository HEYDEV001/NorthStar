package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The tenancy tables (data-model.md section 3) as app_user sees them: RLS, column privileges, the one-active-membership
 * rule (D4), composite tenant foreign keys, and the insert-only audit log. Fixtures are written as postgres, which
 * bypasses RLS; every assertion runs through the real app_user login.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TenancySchemaTests {

    private static final String INSUFFICIENT_PRIVILEGE = "42501"; // also raised for RLS with check violations
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String CHECK_VIOLATION = "23514";

    private final JdbcClient postgres;
    private final AppUserDatabase app;

    TenancySchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.postgres = postgres.jdbc();
        this.app = app;
    }

    @Nested
    class Tenants {

        @Test
        void appUserSeesOnlyItsOwnTenant() {
            UUID a = tenant();
            UUID b = tenant();
            List<UUID> visible = app.as(
                    a,
                    user(),
                    "staff",
                    jdbc -> jdbc.sql("select id from northstar.tenants")
                            .query(UUID.class)
                            .list());
            assertThat(visible).containsExactly(a).doesNotContain(b);
        }

        @Test
        void onlyAdminsCanChangeSettings() {
            UUID tenant = tenant();
            UUID user = user();

            int staffUpdates = app.as(tenant, user, "staff", jdbc -> renameTenant(jdbc, tenant, "By staff"));
            int adminUpdates = app.as(tenant, user, "admin", jdbc -> renameTenant(jdbc, tenant, "By admin"));

            assertThat(staffUpdates).isZero();
            assertThat(adminUpdates).isOne();
            assertThat(tenantColumn(tenant, "name")).isEqualTo("By admin");
        }

        @Test
        void adminCannotChangeStatusPlanActivationOrSlug() {
            UUID tenant = tenant();
            for (String change : new String[] {
                "status = 'active'", "plan_id = gen_random_uuid()", "activated_at = now()", "slug = 'renamed'"
            }) {
                assertFails(
                        INSUFFICIENT_PRIVILEGE,
                        () -> app.run(
                                tenant,
                                user(),
                                "admin",
                                jdbc -> jdbc.sql("update northstar.tenants set " + change + " where id = :id")
                                        .param("id", tenant)
                                        .update()));
            }
        }

        @Test
        void newTenantIsCreatedOnlyForTheContextTenantAndStartsOnboarding() {
            UUID tenant = UUID.randomUUID();
            UUID user = user();

            app.run(tenant, user, "admin", jdbc -> insertTenant(jdbc, tenant));

            assertThat(tenantColumn(tenant, "status")).isEqualTo("onboarding");
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(tenant(), user, "admin", jdbc -> insertTenant(jdbc, UUID.randomUUID())));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            user,
                            "admin",
                            jdbc -> jdbc.sql("""
                                    insert into northstar.tenants (id, name, slug, status)
                                    values (gen_random_uuid(), 'Active', :slug, 'active')""")
                                    .param("slug", "slug-" + UUID.randomUUID())
                                    .update()));
        }

        @Test
        void updatedAtIsSetOnUpdate() {
            UUID tenant = tenant();
            assertThat(tenantColumn(tenant, "updated_at")).isNull();

            app.run(tenant, user(), "admin", jdbc -> renameTenant(jdbc, tenant, "Renamed"));

            assertThat(tenantColumn(tenant, "updated_at")).isNotNull();
        }

        private int renameTenant(JdbcClient jdbc, UUID tenant, String name) {
            return jdbc.sql("update northstar.tenants set name = :name where id = :id")
                    .param("name", name)
                    .param("id", tenant)
                    .update();
        }

        private int insertTenant(JdbcClient jdbc, UUID tenant) {
            return jdbc.sql("insert into northstar.tenants (id, name, slug) values (:id, 'New business', :slug)")
                    .param("id", tenant)
                    .param("slug", "slug-" + tenant)
                    .update();
        }
    }

    @Nested
    class UserProfiles {

        @Test
        void visibleProfilesAreYourOwnAndCurrentTenantMembers() {
            UUID tenant = tenant();
            UUID me = user();
            UUID colleague = user();
            UUID otherTenantMember = user();
            UUID stranger = user();
            membership(tenant, me, "admin", "active");
            membership(tenant, colleague, "staff", "active");
            membership(tenant(), otherTenantMember, "staff", "active");

            List<UUID> visible = app.as(
                    tenant,
                    me,
                    "admin",
                    jdbc -> jdbc.sql("select id from northstar.user_profiles")
                            .query(UUID.class)
                            .list());
            assertThat(visible).containsExactlyInAnyOrder(me, colleague).doesNotContain(otherTenantMember, stranger);
        }

        @Test
        void usersUpdateOnlyTheirOwnProfile() {
            UUID tenant = tenant();
            UUID me = user();
            UUID colleague = user();
            membership(tenant, me, "admin", "active");
            membership(tenant, colleague, "staff", "active");

            int own = app.as(tenant, me, "admin", jdbc -> renameUser(jdbc, me));
            int other = app.as(tenant, me, "admin", jdbc -> renameUser(jdbc, colleague));

            assertThat(own).isOne();
            assertThat(other).isZero();
        }

        @Test
        void isPlatformAdminCannotBeSetByAppUser() {
            UUID tenant = tenant();
            UUID me = user();
            UUID newUser = UUID.randomUUID();

            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            me,
                            "admin",
                            jdbc -> jdbc.sql(
                                            "update northstar.user_profiles set is_platform_admin = true where id = :id")
                                    .param("id", me)
                                    .update()));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            newUser,
                            "admin",
                            jdbc -> jdbc.sql(
                                            "insert into northstar.user_profiles (id, is_platform_admin) values (:id, true)")
                                    .param("id", newUser)
                                    .update()));
        }

        @Test
        void usersCreateOnlyTheirOwnProfile() {
            UUID tenant = tenant();
            UUID me = UUID.randomUUID();

            app.run(tenant, me, "staff", jdbc -> insertProfile(jdbc, me));

            assertThat(postgres.sql("select count(*) from northstar.user_profiles where id = :id")
                            .param("id", me)
                            .query(Integer.class)
                            .single())
                    .isOne();
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(tenant, me, "staff", jdbc -> insertProfile(jdbc, UUID.randomUUID())));
        }

        private int renameUser(JdbcClient jdbc, UUID user) {
            return jdbc.sql("update northstar.user_profiles set full_name = 'Renamed' where id = :id")
                    .param("id", user)
                    .update();
        }

        private int insertProfile(JdbcClient jdbc, UUID user) {
            return jdbc.sql("insert into northstar.user_profiles (id, full_name) values (:id, 'New user')")
                    .param("id", user)
                    .update();
        }
    }

    @Nested
    class Memberships {

        @Test
        void aUserHasAtMostOneActiveMembership() {
            UUID user = user();
            membership(tenant(), user, "admin", "active");
            UUID otherTenant = tenant();

            assertFails(
                    UNIQUE_VIOLATION,
                    () -> app.run(
                            otherTenant, user(), "admin", jdbc -> insertMembership(jdbc, otherTenant, user, "active")));

            UUID invited =
                    app.as(otherTenant, user(), "admin", jdbc -> insertMembership(jdbc, otherTenant, user, "invited"));
            assertFails(
                    UNIQUE_VIOLATION,
                    () -> app.run(
                            otherTenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.memberships set status = 'active' where id = :id")
                                    .param("id", invited)
                                    .update()));
        }

        @Test
        void membershipsAreNeverDeleted() {
            UUID tenant = tenant();
            UUID member = membership(tenant, user(), "staff", "active");
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql("delete from northstar.memberships where id = :id")
                                    .param("id", member)
                                    .update()));
        }

        private UUID insertMembership(JdbcClient jdbc, UUID tenant, UUID user, String status) {
            return jdbc.sql("""
                            insert into northstar.memberships (tenant_id, user_id, role, status)
                            values (:tenant, :user, 'staff', :status) returning id""")
                    .param("tenant", tenant)
                    .param("user", user)
                    .param("status", status)
                    .query(UUID.class)
                    .single();
        }
    }

    @Nested
    class StaffSkillsAndLeave {

        @Test
        void rowsCannotPointAtAnotherTenantsMember() {
            UUID otherTenantMember = membership(tenant(), user(), "staff", "active");
            UUID tenant = tenant();
            UUID adminUser = user();
            UUID admin = membership(tenant, adminUser, "admin", "active");

            assertFails(
                    FOREIGN_KEY_VIOLATION,
                    () -> app.run(tenant, adminUser, "admin", jdbc -> insertSkill(jdbc, tenant, otherTenantMember)));
            assertFails(
                    FOREIGN_KEY_VIOLATION,
                    () -> app.run(
                            tenant, adminUser, "admin", jdbc -> insertLeave(jdbc, tenant, otherTenantMember, admin)));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant, adminUser, "admin", jdbc -> insertLeave(jdbc, tenant, admin, otherTenantMember)));
        }

        @Test
        void skillsCanBeDeletedButNotEditedAndLeaveCannotBeDeleted() {
            UUID tenant = tenant();
            UUID adminUser = user();
            UUID admin = membership(tenant, adminUser, "admin", "active");
            UUID member = membership(tenant, user(), "staff", "active");

            app.run(tenant, adminUser, "admin", jdbc -> insertSkill(jdbc, tenant, member));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> jdbc.sql("update northstar.staff_skills set skill = 'camera'")
                                    .update()));
            int deletedSkills = app.as(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> jdbc.sql("delete from northstar.staff_skills where membership_id = :member")
                            .param("member", member)
                            .update());
            assertThat(deletedSkills).isOne();

            app.run(tenant, adminUser, "admin", jdbc -> insertLeave(jdbc, tenant, member, admin));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> jdbc.sql("delete from northstar.staff_leave where membership_id = :member")
                                    .param("member", member)
                                    .update()));
        }

        @Test
        void leaveEndsOnOrAfterItStartsAndCancellationRecordsWho() {
            UUID tenant = tenant();
            UUID adminUser = user();
            UUID admin = membership(tenant, adminUser, "admin", "active");
            UUID member = membership(tenant, user(), "staff", "active");

            assertFails(
                    CHECK_VIOLATION,
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> leave(jdbc, tenant, member, admin, "2026-12-10", "2026-12-09", null)));

            UUID leave = app.as(tenant, adminUser, "admin", jdbc -> insertLeave(jdbc, tenant, member, admin));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> jdbc.sql("update northstar.staff_leave set cancelled_at = now() where id = :id")
                                    .param("id", leave)
                                    .update()));
            assertFails(
                    CHECK_VIOLATION,
                    () -> postgres.sql("update northstar.staff_leave set cancelled_at = now() where id = :id")
                            .param("id", leave)
                            .update());
            for (String change : List.of("starts_on = starts_on", "reason = 'Changed'", "created_by = created_by")) {
                assertFails(
                        INSUFFICIENT_PRIVILEGE,
                        () -> app.run(
                                tenant,
                                adminUser,
                                "admin",
                                jdbc -> jdbc.sql("update northstar.staff_leave set " + change + " where id = :id")
                                        .param("id", leave)
                                        .update()));
            }
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(tenant, adminUser, "admin", jdbc -> cancel(jdbc, leave, member)));
            assertThat(app.<Integer>as(tenant, adminUser, "admin", jdbc -> cancel(jdbc, leave, admin)))
                    .as("as themselves")
                    .isOne();
            assertThat(app.<Integer>as(tenant, adminUser, "admin", jdbc -> cancel(jdbc, leave, admin)))
                    .as("a cancelled leave stays as it was cancelled")
                    .isZero();
        }

        @Test
        void oneMembersLeaveNeverOverlapsAndLastsAtMost366Days() {
            UUID tenant = tenant();
            UUID adminUser = user();
            UUID admin = membership(tenant, adminUser, "admin", "active");
            UUID member = membership(tenant, user(), "staff", "active");
            UUID colleague = membership(tenant, user(), "staff", "active");

            UUID first = app.as(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> leave(jdbc, tenant, member, admin, "2027-01-10", "2027-01-12", "Family wedding"));
            assertFails(
                    "23P01",
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> leave(jdbc, tenant, member, admin, "2027-01-12", "2027-01-20", null)));
            app.run(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> leave(jdbc, tenant, member, admin, "2027-01-13", "2027-01-13", null));
            app.run(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> leave(jdbc, tenant, colleague, admin, "2027-01-10", "2027-01-12", null));
            app.run(tenant, adminUser, "admin", jdbc -> cancel(jdbc, first, admin));
            app.run(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> leave(jdbc, tenant, member, admin, "2027-01-11", "2027-01-11", null));

            app.run(
                    tenant,
                    adminUser,
                    "admin",
                    jdbc -> leave(jdbc, tenant, member, admin, "2028-01-01", "2028-12-31", null));
            assertFails(
                    CHECK_VIOLATION,
                    () -> app.run(
                            tenant,
                            adminUser,
                            "admin",
                            jdbc -> leave(jdbc, tenant, colleague, admin, "2028-01-01", "2029-01-01", null)));
            for (String reason : List.of("", "a".repeat(201))) {
                assertFails(
                        CHECK_VIOLATION,
                        () -> app.run(
                                tenant,
                                adminUser,
                                "admin",
                                jdbc -> leave(jdbc, tenant, colleague, admin, "2030-01-01", "2030-01-01", reason)));
            }
        }

        @Test
        void aSkillIsNamedOnceIgnoringCaseAndTrimmed() {
            UUID tenant = tenant();
            UUID adminUser = user();
            membership(tenant, adminUser, "admin", "active");
            UUID member = membership(tenant, user(), "staff", "active");

            app.run(tenant, adminUser, "admin", jdbc -> skill(jdbc, tenant, member, "Drone"));
            assertFails(
                    UNIQUE_VIOLATION,
                    () -> app.run(tenant, adminUser, "admin", jdbc -> skill(jdbc, tenant, member, "DRONE")));
            for (String bad : List.of("", " Drone pilot", "Camera ", "a".repeat(51))) {
                assertFails(
                        CHECK_VIOLATION,
                        () -> app.run(tenant, adminUser, "admin", jdbc -> skill(jdbc, tenant, member, bad)));
            }
        }
    }

    @Nested
    class WorkingHoursColumn {

        private static final String WEEK = """
                {"monday": [{"start": "09:00", "end": "13:00"}, {"start": "14:00", "end": "24:00"}],
                 "tuesday": [], "wednesday": [], "thursday": [], "friday": [], "saturday": [], "sunday": []}""";

        @Test
        void onlyAWellFormedWeekIsStored() {
            UUID tenant = tenant();
            for (String bad : List.of(
                    "{}",
                    "[]",
                    "\"09:00-21:00\"",
                    WEEK.replace("\"tuesday\": [], ", ""),
                    WEEK.replace("\"sunday\": []", "\"sunday\": [], \"holiday\": []"),
                    WEEK.replace(
                            "\"monday\": [{\"start\": \"09:00\", \"end\": \"13:00\"}, "
                                    + "{\"start\": \"14:00\", \"end\": \"24:00\"}]",
                            "\"monday\": []"),
                    WEEK.replace("\"14:00\"", "\"13:00\""),
                    WEEK.replace("\"14:00\"", "\"12:00\""),
                    WEEK.replace("\"13:00\"", "\"08:00\"").replace("\"09:00\"", "\"10:00\""),
                    WEEK.replace("\"09:00\"", "\"9:00\""),
                    WEEK.replace("\"09:00\"", "\"24:00\""),
                    WEEK.replace("\"13:00\"", "\"25:00\""),
                    WEEK.replace("\"end\": \"13:00\"", "\"end\": \"13:00\", \"note\": \"lunch\""),
                    WEEK.replace("\"tuesday\": []", "\"tuesday\": {}"),
                    WEEK.replace("\"tuesday\": []", "\"tuesday\": " + elevenRanges()))) {
                assertFails(CHECK_VIOLATION, () -> setWorkingHours(tenant, bad));
            }
            setWorkingHours(tenant, WEEK);
            assertThat(tenantColumn(tenant, "working_hours")).isNotNull();
        }

        @Test
        void onlyAnAdminOfTheBusinessSetsThem() {
            UUID tenant = tenant();
            UUID other = tenant();
            String update = "update northstar.tenants set working_hours = cast(:hours as jsonb) where id = :id";

            assertThat(app.<Integer>as(
                            tenant,
                            user(),
                            "staff",
                            jdbc -> jdbc.sql(update)
                                    .param("hours", WEEK)
                                    .param("id", tenant)
                                    .update()))
                    .isZero();
            assertThat(app.<Integer>as(
                            tenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql(update)
                                    .param("hours", WEEK)
                                    .param("id", other)
                                    .update()))
                    .as("another business's (P9)")
                    .isZero();
            assertThat(app.<Integer>as(
                            tenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql(update)
                                    .param("hours", WEEK)
                                    .param("id", tenant)
                                    .update()))
                    .isOne();
            assertThat(tenantColumn(other, "working_hours")).isNull();
        }

        @Test
        void aDayHasAtMostTenRanges() {
            UUID tenant = tenant();
            String ten = elevenRanges().replaceFirst("\\{[^}]*\\}, ", "");
            setWorkingHours(tenant, WEEK.replace("\"tuesday\": []", "\"tuesday\": " + ten));
            assertFails(
                    CHECK_VIOLATION,
                    () -> setWorkingHours(tenant, WEEK.replace("\"tuesday\": []", "\"tuesday\": " + elevenRanges())));
        }

        /** Eleven half-hour ranges, one each hour from midnight, in order. */
        private static String elevenRanges() {
            return java.util.stream.IntStream.range(0, 11)
                    .mapToObj(hour -> String.format("{\"start\": \"%02d:00\", \"end\": \"%02d:30\"}", hour, hour))
                    .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
        }

        private void setWorkingHours(UUID tenant, String hours) {
            postgres.sql("update northstar.tenants set working_hours = cast(:hours as jsonb) where id = :id")
                    .param("hours", hours)
                    .param("id", tenant)
                    .update();
        }
    }

    @Nested
    class Invites {

        @Test
        void onePendingInvitePerEmailIgnoringCase() {
            UUID tenant = tenant();
            UUID admin = membership(tenant, user(), "admin", "active");

            UUID first = app.as(tenant, user(), "admin", jdbc -> invite(jdbc, tenant, admin, "Asha@Example.com"));
            assertFails(
                    UNIQUE_VIOLATION,
                    () -> app.run(tenant, user(), "admin", jdbc -> invite(jdbc, tenant, admin, "asha@example.COM")));

            app.run(
                    tenant,
                    user(),
                    "admin",
                    jdbc -> jdbc.sql("update northstar.invites set revoked_at = now() where id = :id")
                            .param("id", first)
                            .update());
            UUID reinvited = app.as(tenant, user(), "admin", jdbc -> invite(jdbc, tenant, admin, "asha@example.com"));
            assertThat(reinvited).isNotNull();
        }

        @Test
        void tokenHashIsUniqueAcrossTenants() {
            UUID a = tenant();
            UUID b = tenant();
            UUID adminA = membership(a, user(), "admin", "active");
            UUID adminB = membership(b, user(), "admin", "active");
            String hash = "hash-" + UUID.randomUUID();

            app.run(a, user(), "admin", jdbc -> invite(jdbc, a, adminA, "one@example.com", hash));
            assertFails(
                    UNIQUE_VIOLATION,
                    () -> app.run(b, user(), "admin", jdbc -> invite(jdbc, b, adminB, "two@example.com", hash)));
        }

        @Test
        void inviterMustBeAMemberOfTheSameTenant() {
            UUID otherTenantAdmin = membership(tenant(), user(), "admin", "active");
            UUID tenant = tenant();
            assertFails(
                    FOREIGN_KEY_VIOLATION,
                    () -> app.run(
                            tenant, user(), "admin", jdbc -> invite(jdbc, tenant, otherTenantAdmin, "x@example.com")));
        }

        @Test
        void expiresSevenDaysAfterCreation() {
            UUID tenant = tenant();
            UUID admin = membership(tenant, user(), "admin", "active");
            UUID invite = app.as(tenant, user(), "admin", jdbc -> invite(jdbc, tenant, admin, "late@example.com"));

            assertThat(postgres.sql(
                                    "select expires_at - created_at = interval '7 days' from northstar.invites where id = :id")
                            .param("id", invite)
                            .query(Boolean.class)
                            .single())
                    .isTrue();
        }

        private UUID invite(JdbcClient jdbc, UUID tenant, UUID invitedBy, String email) {
            return invite(jdbc, tenant, invitedBy, email, "hash-" + UUID.randomUUID());
        }

        private UUID invite(JdbcClient jdbc, UUID tenant, UUID invitedBy, String email, String tokenHash) {
            return jdbc.sql("""
                            insert into northstar.invites (tenant_id, email, role, token_hash, invited_by)
                            values (:tenant, :email, 'staff', :hash, :invitedBy) returning id""")
                    .param("tenant", tenant)
                    .param("email", email)
                    .param("hash", tokenHash)
                    .param("invitedBy", invitedBy)
                    .query(UUID.class)
                    .single();
        }
    }

    @Nested
    class AuditLog {

        @Test
        void auditLogIsInsertOnly() {
            UUID tenant = tenant();
            UUID entry = app.as(
                    tenant,
                    user(),
                    "admin",
                    jdbc -> jdbc.sql("""
                            insert into northstar.audit_log (tenant_id, action, target_table)
                            values (:tenant, 'settings.updated', 'tenants') returning id""")
                            .param("tenant", tenant)
                            .query(UUID.class)
                            .single());

            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.audit_log set action = 'changed' where id = :id")
                                    .param("id", entry)
                                    .update()));
            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(
                            tenant,
                            user(),
                            "admin",
                            jdbc -> jdbc.sql("delete from northstar.audit_log where id = :id")
                                    .param("id", entry)
                                    .update()));
        }
    }

    /** Only admins write memberships and invites; staff keep read access (restrictive policies, data-model.md §3). */
    @Nested
    class AdminOnlyMemberWrites {

        @Test
        void staffCannotChangeTheirOwnRole() {
            UUID tenant = tenant();
            UUID staffUser = user();
            UUID own = membership(tenant, staffUser, "staff", "active");

            int updated = app.as(tenant, staffUser, "staff", jdbc -> setMembership(jdbc, own, "role", "admin"));

            assertThat(updated).isZero();
            assertThat(membershipColumn(own, "role")).isEqualTo("staff");
        }

        @Test
        void staffCannotDeactivateAMember() {
            UUID tenant = tenant();
            UUID colleague = membership(tenant, user(), "staff", "active");

            int updated =
                    app.as(tenant, user(), "staff", jdbc -> setMembership(jdbc, colleague, "status", "deactivated"));

            assertThat(updated).isZero();
            assertThat(membershipColumn(colleague, "status")).isEqualTo("active");
        }

        @Test
        void staffCannotCreateAnInvite() {
            UUID tenant = tenant();
            UUID staffMember = membership(tenant, user(), "staff", "active");

            assertFails(
                    INSUFFICIENT_PRIVILEGE,
                    () -> app.run(tenant, user(), "staff", jdbc -> insertInvite(jdbc, tenant, staffMember)));
        }

        @Test
        void staffCannotRevokeAnInvite() {
            UUID tenant = tenant();
            UUID invite = invite(tenant, membership(tenant, user(), "admin", "active"));

            int updated = app.as(tenant, user(), "staff", jdbc -> revokeInvite(jdbc, invite));

            assertThat(updated).isZero();
            assertThat(inviteRevokedAt(invite)).isNull();
        }

        @Test
        void staffCanStillReadMembersAndInvites() {
            UUID tenant = tenant();
            UUID admin = membership(tenant, user(), "admin", "active");
            membership(tenant, user(), "staff", "active");
            invite(tenant, admin);

            int members = app.as(
                    tenant,
                    user(),
                    "staff",
                    jdbc -> jdbc.sql("select count(*) from northstar.memberships")
                            .query(Integer.class)
                            .single());
            int invites = app.as(
                    tenant,
                    user(),
                    "staff",
                    jdbc -> jdbc.sql("select count(*) from northstar.invites")
                            .query(Integer.class)
                            .single());

            assertThat(members).isEqualTo(2);
            assertThat(invites).isOne();
        }

        @Test
        void adminCanChangeRolesDeactivateAndManageInvites() {
            UUID tenant = tenant();
            UUID admin = membership(tenant, user(), "admin", "active");
            UUID colleague = membership(tenant, user(), "staff", "active");

            int promoted = app.as(tenant, user(), "admin", jdbc -> setMembership(jdbc, colleague, "role", "admin"));
            int deactivated =
                    app.as(tenant, user(), "admin", jdbc -> setMembership(jdbc, colleague, "status", "deactivated"));
            UUID invite = app.as(tenant, user(), "admin", jdbc -> insertInvite(jdbc, tenant, admin));
            int revoked = app.as(tenant, user(), "admin", jdbc -> revokeInvite(jdbc, invite));

            assertThat(promoted).isOne();
            assertThat(deactivated).isOne();
            assertThat(revoked).isOne();
            assertThat(inviteRevokedAt(invite)).isNotNull();
        }

        private int setMembership(JdbcClient jdbc, UUID membership, String column, String value) {
            return jdbc.sql("update northstar.memberships set " + column + " = :value where id = :id")
                    .param("value", value)
                    .param("id", membership)
                    .update();
        }

        private UUID insertInvite(JdbcClient jdbc, UUID tenant, UUID invitedBy) {
            return jdbc.sql("""
                            insert into northstar.invites (tenant_id, email, role, token_hash, invited_by)
                            values (:tenant, :email, 'staff', :hash, :invitedBy) returning id""")
                    .param("tenant", tenant)
                    .param("email", UUID.randomUUID() + "@example.com")
                    .param("hash", "hash-" + UUID.randomUUID())
                    .param("invitedBy", invitedBy)
                    .query(UUID.class)
                    .single();
        }

        private int revokeInvite(JdbcClient jdbc, UUID invite) {
            return jdbc.sql("update northstar.invites set revoked_at = now() where id = :id")
                    .param("id", invite)
                    .update();
        }

        private UUID invite(UUID tenant, UUID invitedBy) {
            return postgres.sql("""
                            insert into northstar.invites (tenant_id, email, role, token_hash, invited_by)
                            values (:tenant, :email, 'staff', :hash, :invitedBy) returning id""")
                    .param("tenant", tenant)
                    .param("email", UUID.randomUUID() + "@example.com")
                    .param("hash", "hash-" + UUID.randomUUID())
                    .param("invitedBy", invitedBy)
                    .query(UUID.class)
                    .single();
        }

        private Object membershipColumn(UUID membership, String column) {
            return postgres.sql("select " + column + " as value from northstar.memberships where id = :id")
                    .param("id", membership)
                    .query()
                    .singleRow()
                    .get("value");
        }

        private Object inviteRevokedAt(UUID invite) {
            return postgres.sql("select revoked_at as value from northstar.invites where id = :id")
                    .param("id", invite)
                    .query()
                    .singleRow()
                    .get("value");
        }
    }

    // Fixtures, written as postgres (bypasses RLS). Random IDs and slugs keep tests independent in the shared database.

    private UUID tenant() {
        UUID id = UUID.randomUUID();
        postgres.sql("insert into northstar.tenants (id, name, slug) values (:id, 'Test business', :slug)")
                .param("id", id)
                .param("slug", "slug-" + id)
                .update();
        return id;
    }

    private UUID user() {
        UUID id = UUID.randomUUID();
        postgres.sql("insert into northstar.user_profiles (id, full_name) values (:id, 'Test user')")
                .param("id", id)
                .update();
        return id;
    }

    private UUID membership(UUID tenant, UUID user, String role, String status) {
        return postgres.sql("""
                        insert into northstar.memberships (tenant_id, user_id, role, status)
                        values (:tenant, :user, :role, :status) returning id""")
                .param("tenant", tenant)
                .param("user", user)
                .param("role", role)
                .param("status", status)
                .query(UUID.class)
                .single();
    }

    @Test
    void P11_staffReadOnlyTheirOwnSkillsAndLeaveAndWriteNone() {
        UUID tenant = tenant();
        UUID adminUser = user();
        UUID admin = membership(tenant, adminUser, "admin", "active");
        UUID staffUser = user();
        UUID staff = membership(tenant, staffUser, "staff", "active");
        UUID colleague = membership(tenant, user(), "staff", "active");
        for (UUID member : List.of(staff, colleague)) {
            app.run(tenant, adminUser, "admin", jdbc -> {
                insertSkill(jdbc, tenant, member);
                insertLeave(jdbc, tenant, member, admin);
            });
        }

        for (String table : List.of("staff_skills", "staff_leave")) {
            assertThat(app.<List<UUID>>as(tenant, staffUser, "staff", jdbc -> members(jdbc, table)))
                    .as(table + " for a staff member")
                    .containsExactly(staff);
            assertThat(app.<List<UUID>>as(tenant, adminUser, "admin", jdbc -> members(jdbc, table)))
                    .as(table + " for an admin")
                    .containsExactlyInAnyOrder(staff, colleague);
            assertThat(app.<List<UUID>>as(
                            tenant,
                            com.northstar.tenancy.TenantContext.SYSTEM_USER_ID,
                            "system",
                            jdbc -> members(jdbc, table)))
                    .as(table + " for the system actor")
                    .containsExactlyInAnyOrder(staff, colleague);
        }
        assertFails(
                INSUFFICIENT_PRIVILEGE,
                () -> app.run(tenant, staffUser, "staff", jdbc -> skill(jdbc, tenant, staff, "Editing")));
        assertFails(
                INSUFFICIENT_PRIVILEGE,
                () -> app.run(
                        tenant,
                        staffUser,
                        "staff",
                        jdbc -> leave(jdbc, tenant, staff, staff, "2027-02-01", "2027-02-01", null)));
        assertFails(
                INSUFFICIENT_PRIVILEGE,
                () -> app.run(
                        tenant,
                        com.northstar.tenancy.TenantContext.SYSTEM_USER_ID,
                        "system",
                        jdbc -> skill(jdbc, tenant, staff, "Editing")));
        assertThat(app.<Integer>as(
                        tenant,
                        staffUser,
                        "staff",
                        jdbc -> jdbc.sql("update northstar.staff_leave set cancelled_at = now(), cancelled_by = :me")
                                .param("me", staff)
                                .update()))
                .isZero();
        assertThat(app.<Integer>as(
                        tenant,
                        staffUser,
                        "staff",
                        jdbc -> jdbc.sql("delete from northstar.staff_skills").update()))
                .isZero();
        postgres.sql("update northstar.memberships set status = 'deactivated' where id = :id")
                .param("id", staff)
                .update();
        for (String table : List.of("staff_skills", "staff_leave")) {
            assertThat(app.<List<UUID>>as(tenant, staffUser, "staff", jdbc -> members(jdbc, table)))
                    .as(table + " for a deactivated member")
                    .isEmpty();
        }
    }

    private List<UUID> members(JdbcClient jdbc, String table) {
        return jdbc.sql("select distinct membership_id from northstar." + table)
                .query(UUID.class)
                .list();
    }

    private int insertSkill(JdbcClient jdbc, UUID tenant, UUID member) {
        return skill(jdbc, tenant, member, "drone");
    }

    private int skill(JdbcClient jdbc, UUID tenant, UUID member, String skill) {
        return jdbc.sql("insert into northstar.staff_skills (tenant_id, membership_id, skill) values (:t, :m, :s)")
                .param("t", tenant)
                .param("m", member)
                .param("s", skill)
                .update();
    }

    private UUID insertLeave(JdbcClient jdbc, UUID tenant, UUID member, UUID createdBy) {
        return leave(jdbc, tenant, member, createdBy, "2026-12-01", "2026-12-03", null);
    }

    private UUID leave(
            JdbcClient jdbc, UUID tenant, UUID member, UUID createdBy, String starts, String ends, String reason) {
        return jdbc.sql("""
                        insert into northstar.staff_leave
                          (tenant_id, membership_id, starts_on, ends_on, reason, created_by)
                        values (:tenant, :member, cast(:starts as date), cast(:ends as date), :reason, :createdBy)
                        returning id""")
                .param("tenant", tenant)
                .param("member", member)
                .param("starts", starts)
                .param("ends", ends)
                .param("reason", reason)
                .param("createdBy", createdBy)
                .query(UUID.class)
                .single();
    }

    private int cancel(JdbcClient jdbc, UUID leave, UUID cancelledBy) {
        return jdbc.sql("update northstar.staff_leave set cancelled_at = now(), cancelled_by = :by where id = :id")
                .param("by", cancelledBy)
                .param("id", leave)
                .update();
    }

    private Object tenantColumn(UUID tenant, String column) {
        return postgres.sql("select " + column + " as value from northstar.tenants where id = :id")
                .param("id", tenant)
                .query()
                .singleRow()
                .get("value");
    }

    private static void assertFails(String sqlState, ThrowingCallable call) {
        assertThatThrownBy(call).satisfies(error -> assertThat(sqlState(error)).isEqualTo(sqlState));
    }

    private static String sqlState(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) return sql.getSQLState();
        }
        return null;
    }
}
