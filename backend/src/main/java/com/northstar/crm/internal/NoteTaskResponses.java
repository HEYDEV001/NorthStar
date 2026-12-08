package com.northstar.crm.internal;

import com.northstar.workflow.LeadNotes;
import com.northstar.workflow.LeadTasks;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The JSON shapes of a lead's notes and tasks (step 3.9b, workflow-spec.md section 3). Every field is always present,
 * null when it has no value. toString leaves out a note's text and a task's title.
 */
final class NoteTaskResponses {

    private NoteTaskResponses() {}

    /** A note; body is null once deleted. */
    record NoteResponse(
            UUID id,
            UUID leadId,
            String kind,
            String body,
            UUID authorMembershipId,
            Instant createdAt,
            Instant deletedAt,
            UUID deletedByMembershipId) {

        static NoteResponse of(LeadNotes.Note note) {
            return new NoteResponse(
                    note.id(),
                    note.leadId(),
                    note.kind().code(),
                    note.body(),
                    note.authorMembershipId(),
                    note.createdAt(),
                    note.deletedAt(),
                    note.deletedByMembershipId());
        }

        @Override
        public String toString() {
            return "NoteResponse[id=" + id + ", kind=" + kind + "]";
        }
    }

    /** A page of a lead's notes, newest first. */
    record NotesPageResponse(List<NoteResponse> items, String nextCursor) {}

    /** A task. */
    record TaskResponse(
            UUID id,
            UUID leadId,
            String title,
            UUID ownerMembershipId,
            Instant dueAt,
            String status,
            Instant completedAt,
            String cancelReason,
            UUID createdByMembershipId,
            Instant createdAt) {

        static TaskResponse of(LeadTasks.Task task) {
            return new TaskResponse(
                    task.id(),
                    task.leadId(),
                    task.title(),
                    task.ownerMembershipId(),
                    task.dueAt(),
                    task.status(),
                    task.completedAt(),
                    task.cancelReason(),
                    task.createdByMembershipId(),
                    task.createdAt());
        }

        @Override
        public String toString() {
            return "TaskResponse[id=" + id + ", status=" + status + "]";
        }
    }
}
