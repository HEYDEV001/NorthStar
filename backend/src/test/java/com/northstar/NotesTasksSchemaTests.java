package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The {@code notes} and {@code tasks} tables (step 3.9b, data-model.md sections 8 and 12; workflow-spec.md section 3)
 * through app_user with RLS on: who writes a note or opens a task, as whom; their checks and column grants; a note's text
 * never rewritten, only cleared, and its deletion final (NSN01); a task's status moving only from open, and its owner
 * changed only while open, by an admin (NST01); an operator's own login not bound by either. Also the timeline's note
 * and task rows and the five new request key operations.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class NotesTasksSchemaTests {

    private static final String DENIED = "42501";
    private static final String CHECK = "23514";

    private final PostgresAdmin postgres;
    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    NotesTasksSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.postgres = postgres;
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    /** A business with an admin and two staff members, each staff member with a lead of their own. */
    private record Shop(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague,
            UUID lead,
            UUID colleaguesLead) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        UUID version = data.workflowVersion(owner.tenantId());
        return new Shop(
                owner.tenantId(),
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                colleagueUser,
                colleague,
                data.lead(owner.tenantId(), version, staff),
                data.lead(owner.tenantId(), version, colleague));
    }

    // Notes

    @Test
    void aNoteIsWrittenByAnAdminOrTheLeadsStaffMemberOnlyAsItsAuthor() {
        Shop shop = shop();

        assertThat(sqlState(() -> note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "call", "Rang")))
                .isNull();
        assertThat(sqlState(
                        () -> note(shop, shop.adminUser(), "admin", shop.lead(), shop.adminMembership(), "note", "x")))
                .as("an admin, on any lead")
                .isNull();
        assertThat(sqlState(
                        () -> note(shop, shop.staffUser(), "staff", shop.colleaguesLead(), shop.staff(), "note", "x")))
                .as("a staff member on another member's lead (P11)")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> note(shop, shop.staffUser(), "staff", shop.lead(), shop.colleague(), "note", "x")))
                .as("as another author")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> note(shop, shop.adminUser(), "admin", shop.lead(), shop.staff(), "note", "x")))
                .as("an admin as another author")
                .isEqualTo(DENIED);
        assertThat(sqlState(() ->
                        note(shop, TenantContext.SYSTEM_USER_ID, "system", shop.lead(), shop.staff(), "note", "x")))
                .as("the system actor writes no note")
                .isEqualTo(DENIED);
    }

    @Test
    void aNotesKindAndTextAreChecked() {
        Shop shop = shop();

        assertThat(sqlState(() -> note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "email", "x")))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "note", "")))
                .isEqualTo(CHECK);
        assertThat(sqlState(() ->
                        note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "note", "é".repeat(4000))))
                .as("4000 characters, not bytes")
                .isNull();
        assertThat(sqlState(() ->
                        note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "note", "x".repeat(4001))))
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> admin.sql("""
                                insert into northstar.notes (tenant_id, lead_id, kind, body, author_membership_id,
                                                             deleted_at)
                                values (:t, :lead, 'note', null, :m, now())""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("m", shop.staff())
                        .update()))
                .as("a deletion names its member")
                .isEqualTo(CHECK);
    }

    @Test
    void aNoteIsDeletedByItsAuthorOrAnAdminOnceAsTheCaller() {
        Shop shop = shop();
        UUID staffs = note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "note", "Prefers mornings");
        UUID admins = note(shop, shop.adminUser(), "admin", shop.lead(), shop.adminMembership(), "call", "Rang");
        UUID other = note(shop, shop.adminUser(), "admin", shop.lead(), shop.adminMembership(), "note", "x");

        assertThat(deleteNote(shop, shop.staffUser(), "staff", admins, shop.staff()))
                .as("a staff member does not see another author's note to delete it")
                .isZero();
        assertThat(sqlState(() -> deleteNote(shop, shop.staffUser(), "staff", staffs, shop.colleague())))
                .as("the deleter recorded is the caller")
                .isEqualTo(DENIED);
        assertThat(deleteNote(shop, shop.staffUser(), "staff", staffs, shop.staff()))
                .isOne();
        assertThat(deleteNote(shop, shop.adminUser(), "admin", admins, shop.adminMembership()))
                .isOne();
        assertThat(noteState(staffs)).isEqualTo("null|deleted|" + shop.staff());
        assertThat(noteState(admins)).isEqualTo("null|deleted|" + shop.adminMembership());

        assertThat(sqlState(() -> deleteNote(shop, shop.adminUser(), "admin", staffs, shop.adminMembership())))
                .as("a deletion is final")
                .isEqualTo("NSN01");
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("""
                                        update northstar.notes set deleted_at = null, deleted_by_membership_id = null
                                        where id = :id""").param("id", staffs).update())))
                .as("and never undone")
                .isEqualTo("NSN01");
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("update northstar.notes set body = 'Rewritten' where id = :id")
                                .param("id", other)
                                .update())))
                .as("a note's text is never rewritten")
                .isEqualTo("NSN01");
        for (String column : List.of("kind = 'call'", "author_membership_id = null", "created_at = now()")) {
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            shop.adminUser(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.notes set " + column + " where id = :id")
                                    .param("id", other)
                                    .update())))
                    .as(column)
                    .isEqualTo(DENIED);
        }
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("delete from northstar.notes where id = :id")
                                .param("id", other)
                                .update())))
                .as("never deleted")
                .isEqualTo(DENIED);

        // An operator's own login may correct either.
        postgres.rolledBack(jdbc -> {
            jdbc.sql("set local role migrator").update();
            assertThat(jdbc.sql("""
                                    update northstar.notes
                                    set body = 'Restored', deleted_at = null, deleted_by_membership_id = null
                                    where id = :id""").param("id", staffs).update()).isOne();
            assertThat(jdbc.sql("update northstar.notes set body = 'Corrected' where id = :id")
                            .param("id", other)
                            .update())
                    .isOne();
        });
    }

    // Tasks

    @Test
    void aTaskIsOpenedByAStaffMemberForThemselvesByAnAdminAsItsCreatorOrByTheSystem() {
        Shop shop = shop();

        assertThat(sqlState(() -> task(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), shop.staff())))
                .isNull();
        assertThat(sqlState(
                        () -> task(shop, shop.adminUser(), "admin", shop.lead(), shop.staff(), shop.adminMembership())))
                .as("an admin for the lead's assignee")
                .isNull();
        assertThat(sqlState(() -> task(shop, TenantContext.SYSTEM_USER_ID, "system", shop.lead(), shop.staff(), null)))
                .as("the system actor (a job step's, step 3.9c)")
                .isNull();
        assertThat(sqlState(
                        () -> task(shop, shop.staffUser(), "staff", shop.lead(), shop.adminMembership(), shop.staff())))
                .as("a staff member for someone else")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> task(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), null)))
                .as("a staff member's task names its creator")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> task(shop, shop.adminUser(), "admin", shop.lead(), shop.staff(), shop.staff())))
                .as("an admin as another creator")
                .isEqualTo(DENIED);
        assertThat(sqlState(
                        () -> task(shop, shop.staffUser(), "staff", shop.colleaguesLead(), shop.staff(), shop.staff())))
                .as("a staff member on another member's lead (P11)")
                .isEqualTo(DENIED);
    }

    @Test
    void aTasksTitleStatusAndCompletionAreChecked() {
        Shop shop = shop();
        UUID open = task(shop, shop.adminUser(), "admin", shop.lead(), shop.staff(), shop.adminMembership());

        assertThat(sqlState(() -> admin.sql("""
                                insert into northstar.tasks (tenant_id, lead_id, title, owner_membership_id)
                                values (:t, :lead, '', :m)""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("m", shop.staff())
                        .update()))
                .isEqualTo(CHECK);
        for (String change : List.of(
                "status = 'overdue'",
                "status = 'done'",
                "status = 'cancelled'",
                "status = 'cancelled', cancel_reason = 'Lead Closed'",
                "completed_at = now()",
                "cancel_reason = 'lead_closed'")) {
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            shop.adminUser(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.tasks set " + change + " where id = :id")
                                    .param("id", open)
                                    .update())))
                    .as(change)
                    .isEqualTo(CHECK);
        }
        for (String column : List.of("title = 'Other'", "due_at = now()", "lead_id = lead_id", "created_at = now()")) {
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            shop.adminUser(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.tasks set " + column + " where id = :id")
                                    .param("id", open)
                                    .update())))
                    .as(column)
                    .isEqualTo(DENIED);
        }
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("delete from northstar.tasks where id = :id")
                                .param("id", open)
                                .update())))
                .as("never deleted")
                .isEqualTo(DENIED);
    }

    @Test
    void aTaskIsDoneOrCancelledOnceAndOnlyAnAdminMovesItWhileOpen() {
        Shop shop = shop();
        UUID done = task(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), shop.staff());
        UUID moved = task(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), shop.staff());

        assertThat(sqlState(
                        () -> update(shop, shop.staffUser(), "staff", done, "status = 'done', completed_at = now()")))
                .isNull();
        for (String change : List.of(
                "status = 'cancelled', completed_at = null, cancel_reason = 'member_cancelled'",
                "status = 'open', completed_at = null")) {
            assertThat(sqlState(() -> update(shop, shop.adminUser(), "admin", done, change)))
                    .as(change)
                    .isEqualTo("NST01");
        }
        assertThat(sqlState(() -> update(
                        shop, shop.adminUser(), "admin", done, "owner_membership_id = '" + shop.colleague() + "'")))
                .as("a closed task keeps its owner")
                .isEqualTo("NST01");

        for (String role : List.of("staff", "system")) {
            UUID user = role.equals("staff") ? shop.staffUser() : TenantContext.SYSTEM_USER_ID;
            assertThat(sqlState(
                            () -> update(shop, user, role, moved, "owner_membership_id = '" + shop.colleague() + "'")))
                    .as(role + " moves no task")
                    .isEqualTo("NST01");
        }
        assertThat(sqlState(() -> update(
                        shop, shop.adminUser(), "admin", moved, "owner_membership_id = '" + shop.colleague() + "'")))
                .isNull();
        assertThat(sqlState(() -> update(
                        shop,
                        TenantContext.SYSTEM_USER_ID,
                        "system",
                        moved,
                        "status = 'cancelled', cancel_reason = 'lead_closed'")))
                .as("the system actor cancels an open task")
                .isNull();
        assertThat(admin.sql("select status || '|' || owner_membership_id from northstar.tasks where id = :id")
                        .param("id", moved)
                        .query(String.class)
                        .single())
                .isEqualTo("cancelled|" + shop.colleague());

        UUID colleagues =
                task(shop, shop.colleagueUser(), "staff", shop.colleaguesLead(), shop.colleague(), shop.colleague());
        int seen = app.as(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                jdbc -> jdbc.sql("update northstar.tasks set status = 'done', completed_at = now() where id = :id")
                        .param("id", colleagues)
                        .update());
        assertThat(seen)
                .as("a staff member does not see another member's lead's tasks (P11)")
                .isZero();

        // An operator's own login may correct either.
        postgres.rolledBack(jdbc -> {
            jdbc.sql("set local role migrator").update();
            assertThat(jdbc.sql("""
                                    update northstar.tasks
                                    set status = 'open', completed_at = null, owner_membership_id = :m
                                    where id = :id""")
                            .param("m", shop.colleague())
                            .param("id", done)
                            .update())
                    .isOne();
        });
    }

    // The timeline and request keys

    @Test
    void theTimelineTakesNoteAndTaskRowsAndRequestKeysTheNewOperations() {
        Shop shop = shop();
        UUID note = note(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), "note", "x");
        UUID task = task(shop, shop.staffUser(), "staff", shop.lead(), shop.staff(), shop.staff());
        UUID contact = admin.sql("select contact_id from northstar.leads where id = :id")
                .param("id", shop.lead())
                .query(UUID.class)
                .single();

        for (String row : List.of("note|notes|" + note, "task|tasks|" + task)) {
            String[] parts = row.split("\\|");
            int inserted = app.as(
                    shop.tenant(),
                    shop.staffUser(),
                    "staff",
                    jdbc -> jdbc.sql("""
                            insert into northstar.timeline_events
                              (tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, ref_table, ref_id,
                               summary, data)
                            values (:t, :lead, :contact, :type, 'staff', :m, :ref, :id, 'added', '{}')""")
                            .param("t", shop.tenant())
                            .param("lead", shop.lead())
                            .param("contact", contact)
                            .param("type", parts[0])
                            .param("m", shop.staff())
                            .param("ref", parts[1])
                            .param("id", UUID.fromString(parts[2]))
                            .update());
            assertThat(inserted).as(row).isOne();
        }

        for (String operation : List.of("note.create", "note.delete", "task.create", "task.complete", "task.cancel")) {
            int keys = app.as(
                    shop.tenant(),
                    shop.staffUser(),
                    "staff",
                    jdbc -> jdbc.sql("""
                            insert into northstar.request_keys
                              (tenant_id, membership_id, operation, idempotency_key, request_hash, target_id)
                            values (:t, :m, :op, :key, :hash, gen_random_uuid())""")
                            .param("t", shop.tenant())
                            .param("m", shop.staff())
                            .param("op", operation)
                            .param("key", "schema-" + UUID.randomUUID())
                            .param("hash", "0".repeat(64))
                            .update());
            assertThat(keys).as(operation).isOne();
        }
    }

    // Helpers

    private UUID note(Shop shop, UUID user, String role, UUID lead, UUID author, String kind, String body) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                insert into northstar.notes (tenant_id, lead_id, kind, body, author_membership_id)
                                values (:t, :lead, :kind, :body, :author) returning id""")
                        .param("t", shop.tenant())
                        .param("lead", lead)
                        .param("kind", kind)
                        .param("body", body)
                        .param("author", author)
                        .query(UUID.class)
                        .single());
    }

    private int deleteNote(Shop shop, UUID user, String role, UUID note, UUID deleter) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                update northstar.notes
                                set body = null, deleted_at = now(), deleted_by_membership_id = :m
                                where id = :id""").param("m", deleter).param("id", note).update());
    }

    /** body|deleted or not|deleted by. */
    private String noteState(UUID note) {
        return admin.sql("""
                        select coalesce(body, 'null') || '|'
                               || case when deleted_at is null then 'kept' else 'deleted' end || '|'
                               || coalesce(cast(deleted_by_membership_id as text), '')
                        from northstar.notes where id = :id""").param("id", note).query(String.class).single();
    }

    private UUID task(Shop shop, UUID user, String role, UUID lead, UUID owner, UUID createdBy) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                insert into northstar.tasks
                                  (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id)
                                values (:t, :lead, 'Call back', :owner, :by) returning id""")
                        .param("t", shop.tenant())
                        .param("lead", lead)
                        .param("owner", owner)
                        .param("by", createdBy)
                        .query(UUID.class)
                        .single());
    }

    private void update(Shop shop, UUID user, String role, UUID task, String change) {
        app.run(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("update northstar.tasks set " + change + " where id = :id")
                        .param("id", task)
                        .update());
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
