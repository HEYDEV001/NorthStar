package com.northstar.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A lead's notes and logged calls (step 3.9b, workflow-spec.md section 3). Every method runs only inside the caller's
 * transaction, as an admin or a staff member, in the current tenant, with RLS: a staff member sees and writes the notes
 * of their own leads only. A note of a lead the caller cannot see, a deleted lead's or another business's is not found
 * (P9, P11).
 *
 * <p>A note's text is the member's: it never appears in a log, the timeline, the audit log or an exception, and toString
 * leaves it out. Deleting a note clears its text and keeps the row as a tombstone.
 */
public interface LeadNotes {

    int MAX_PAGE = 100;

    /** A note's longest text, in characters (Unicode code points). */
    int MAX_BODY = 4000;

    /**
     * Writes a note with this ID on the lead, with the caller as its author, and its {@code note} timeline row.
     *
     * @throws com.northstar.api.NotFoundException for a lead the caller cannot see
     */
    Note add(UUID leadId, NoteKind kind, String body, UUID noteId);

    /**
     * Deletes the note: its text cleared, the caller recorded as its deleter, and a {@code note} timeline row. Its
     * author's or an admin's (403 {@code not_note_author}). False, changing nothing, when it was deleted already.
     *
     * @throws com.northstar.api.NotFoundException for a note the caller cannot see
     */
    boolean delete(UUID noteId);

    /** The note as the caller sees it: empty for one they cannot see, or one of a deleted lead. */
    Optional<Note> note(UUID noteId);

    /**
     * Up to {@code limit} notes (1 to {@value #MAX_PAGE}) of the lead, newest first, after {@code after} (null: from
     * the newest), tombstones included. Empty when the caller cannot see the lead.
     */
    Optional<Page> page(UUID leadId, Position after, int limit);

    /** Where a page ends: the last note's creation time (to the microsecond, as stored) and ID, which breaks ties. */
    record Position(Instant createdAt, UUID id) {

        public Position {
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(id, "id");
        }
    }

    /** A page of notes and where the next one starts (null when this is the last). */
    record Page(List<Note> notes, Position next) {

        public Page {
            notes = List.copyOf(notes);
        }
    }

    /** A note; body is null once deleted (deletedAt and deletedByMembershipId then set). */
    record Note(
            UUID id,
            UUID leadId,
            NoteKind kind,
            String body,
            UUID authorMembershipId,
            Instant createdAt,
            Instant deletedAt,
            UUID deletedByMembershipId) {

        public Note {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(authorMembershipId, "authorMembershipId");
            Objects.requireNonNull(createdAt, "createdAt");
        }

        @Override
        public String toString() {
            return "Note[id=" + id + ", leadId=" + leadId + ", kind=" + kind + ", deleted=" + (deletedAt != null) + "]";
        }
    }
}
