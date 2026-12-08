package com.northstar.workflow.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadNotes;
import com.northstar.workflow.NoteKind;
import com.northstar.workflow.internal.StageChanges.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link LeadNotes} (step 3.9b, workflow-spec.md section 3). MANDATORY: every call joins the caller's transaction.
 * Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7); every read is of a note whose lead
 * is not deleted. A note locks only itself (section 6).
 *
 * <p>Logs carry IDs and codes only, never a note's text.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadNotesService implements LeadNotes {

    private static final Logger log = LoggerFactory.getLogger(LeadNotesService.class);

    static final String NOTE = "note";

    private static final String LEAD_CONTACT = """
            select contact_id from northstar.leads where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String COLUMNS = """
            n.id, n.lead_id, n.kind, n.body, n.author_membership_id, n.created_at, n.deleted_at,
            n.deleted_by_membership_id""";

    private static final String VISIBLE = """
            from northstar.notes n
            join northstar.leads l on l.tenant_id = n.tenant_id and l.id = n.lead_id and l.deleted_at is null
            where n.tenant_id = ?""";

    private static final String FIND = "select " + COLUMNS + " " + VISIBLE + " and n.id = ?";

    private static final String LOCK =
            "select " + COLUMNS + ", l.contact_id " + VISIBLE + " and n.id = ? for update of n";

    // A lead's notes, newest first (notes_by_lead), after a position; one more than asked, to know a next page exists.
    private static final String PAGE = "select " + COLUMNS + " " + VISIBLE + """
             and n.lead_id = ?
              and (cast(? as timestamptz) is null or (n.created_at, n.id) < (cast(? as timestamptz), cast(? as uuid)))
            order by n.created_at desc, n.id desc
            limit ?""";

    private static final String INSERT = """
            insert into northstar.notes (id, tenant_id, lead_id, kind, body, author_membership_id)
            values (?, ?, ?, ?, ?, ?)""";

    private static final String DELETE = """
            update northstar.notes set body = null, deleted_at = now(), deleted_by_membership_id = ?
            where tenant_id = ? and id = ? and deleted_at is null""";

    private final JdbcClient jdbc;
    private final TimelineRows timeline;
    private final TenantDirectory tenants;

    LeadNotesService(JdbcClient jdbc, TimelineRows timeline, TenantDirectory tenants) {
        this.jdbc = jdbc;
        this.timeline = timeline;
        this.tenants = tenants;
    }

    @Override
    public Note add(UUID leadId, NoteKind kind, String body, UUID noteId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(noteId, "noteId");
        UUID tenant = member().tenantId();
        UUID me = membership();
        UUID contact = jdbc.sql(LEAD_CONTACT)
                .param(tenant)
                .param(leadId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> {
                    log.info("note.add_refused lead_id={} reason=not_found", leadId);
                    return new NotFoundException("lead", leadId);
                });
        jdbc.sql(INSERT)
                .param(noteId)
                .param(tenant)
                .param(leadId)
                .param(kind.code())
                .param(body)
                .param(me)
                .update();
        row(leadId, contact, noteId, me, "added", kind);
        log.info("note.added note_id={} lead_id={} kind={} actor_membership_id={}", noteId, leadId, kind.code(), me);
        return note(noteId)
                .orElseThrow(() -> new IllegalStateException("A note just written is visible to its author"));
    }

    @Override
    public boolean delete(UUID noteId) {
        Objects.requireNonNull(noteId, "noteId");
        TenantContext context = member();
        UUID me = membership();
        // The author first, on a plain read: a row lock applies the update policy, which hides another author's note
        // from a staff member, and their refusal is 403, not 404. A note's author never changes.
        Note seen = note(noteId).orElseThrow(() -> notFound(noteId));
        if (context.role() != Role.ADMIN && !seen.authorMembershipId().equals(me)) {
            log.info("note.delete_refused note_id={} reason=not_note_author", noteId);
            throw new ForbiddenException("not_note_author", "Only the note's author or an admin may delete it");
        }
        record Locked(Note note, UUID contactId) {}
        Locked locked = jdbc.sql(LOCK)
                .param(context.tenantId())
                .param(noteId)
                .query((row, n) -> new Locked(note(row, n), row.getObject("contact_id", UUID.class)))
                .optional()
                .orElseThrow(() -> notFound(noteId));
        Note note = locked.note();
        if (note.deletedAt() != null) {
            log.info("note.delete_unchanged note_id={}", noteId);
            return false;
        }
        int updated = jdbc.sql(DELETE)
                .param(me)
                .param(context.tenantId())
                .param(noteId)
                .update();
        if (updated != 1) throw new IllegalStateException("A note locked for deletion is deleted");
        row(note.leadId(), locked.contactId(), noteId, me, "deleted", note.kind());
        log.info("note.deleted note_id={} lead_id={} actor_membership_id={}", noteId, note.leadId(), me);
        return true;
    }

    @Override
    public Optional<Note> note(UUID noteId) {
        Objects.requireNonNull(noteId, "noteId");
        return jdbc.sql(FIND)
                .param(member().tenantId())
                .param(noteId)
                .query(LeadNotesService::note)
                .optional();
    }

    @Override
    public Optional<Page> page(UUID leadId, Position after, int limit) {
        Objects.requireNonNull(leadId, "leadId");
        if (limit < 1 || limit > MAX_PAGE)
            throw new IllegalArgumentException("A page holds 1 to " + MAX_PAGE + " notes");
        UUID tenant = member().tenantId();
        if (jdbc.sql(LEAD_CONTACT)
                .param(tenant)
                .param(leadId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            return Optional.empty();
        }
        OffsetDateTime at = after == null ? null : OffsetDateTime.ofInstant(after.createdAt(), ZoneOffset.UTC);
        List<Note> notes = jdbc.sql(PAGE)
                .param(tenant)
                .param(leadId)
                .param(at)
                .param(at)
                .param(after == null ? null : after.id())
                .param(limit + 1)
                .query(LeadNotesService::note)
                .list();
        Position next = null;
        if (notes.size() > limit) {
            notes = notes.subList(0, limit);
            Note last = notes.getLast();
            next = new Position(last.createdAt(), last.id());
        }
        return Optional.of(new Page(notes, next));
    }

    private static NotFoundException notFound(UUID noteId) {
        log.info("note.delete_refused note_id={} reason=not_found", noteId);
        return new NotFoundException("note", noteId);
    }

    /** The note's timeline row: data its kind, never its text. */
    private void row(UUID leadId, UUID contactId, UUID noteId, UUID me, String summary, NoteKind kind) {
        ObjectNode data = timeline.data();
        data.put("kind", kind.code());
        timeline.insert(leadId, contactId, NOTE, Actor.staff(me), "notes", noteId, summary, data);
    }

    private UUID membership() {
        return tenants.currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Notes are read and written by admins and staff only");
        }
        return context;
    }

    private static Note note(ResultSet row, int n) throws SQLException {
        return new Note(
                row.getObject("id", UUID.class),
                row.getObject("lead_id", UUID.class),
                NoteKind.fromCode(row.getString("kind"))
                        .orElseThrow(() -> new IllegalStateException("A stored note kind is known")),
                row.getString("body"),
                row.getObject("author_membership_id", UUID.class),
                instant(row.getObject("created_at", OffsetDateTime.class)),
                instant(row.getObject("deleted_at", OffsetDateTime.class)),
                row.getObject("deleted_by_membership_id", UUID.class));
    }

    private static Instant instant(OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }
}
