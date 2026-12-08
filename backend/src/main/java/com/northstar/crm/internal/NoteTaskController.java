package com.northstar.crm.internal;

import com.northstar.api.NotFoundException;
import com.northstar.crm.internal.NoteTaskResponses.NoteResponse;
import com.northstar.crm.internal.NoteTaskResponses.NotesPageResponse;
import com.northstar.crm.internal.NoteTaskResponses.TaskResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadNotes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A lead's notes and tasks (step 3.9b, workflow-spec.md section 3), for admins and staff: an admin on every lead of the
 * business, a staff member on their own leads only; a note or task of another member's lead, a deleted lead's or
 * another business's is the same 404 as a missing one (P9, P11). Every write takes an {@value IdempotencyKeyHeader#NAME}
 * header (P21). Notes page newest first by an opaque cursor: {@code limit} 1 to {@value LeadNotes#MAX_PAGE} (50 by
 * default), {@code cursor} the previous page's {@code nextCursor}.
 */
@RestController
class NoteTaskController {

    private static final String DEFAULT_LIMIT = "50";

    private final LeadNoteRequests noteRequests;
    private final LeadTaskRequests taskRequests;
    private final LeadReads reads;

    NoteTaskController(LeadNoteRequests noteRequests, LeadTaskRequests taskRequests, LeadReads reads) {
        this.noteRequests = noteRequests;
        this.taskRequests = taskRequests;
        this.reads = reads;
    }

    @GetMapping("/leads/{leadId}/notes")
    NotesPageResponse notes(
            @PathVariable UUID leadId,
            @RequestParam(required = false) @Size(min = 1, max = 200) String cursor,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Min(1) @Max(LeadNotes.MAX_PAGE) int limit) {
        member();
        return reads.notes(leadId, NotesCursor.decode(leadId, cursor), limit)
                .orElseThrow(() -> new NotFoundException("lead", leadId));
    }

    @PostMapping("/leads/{leadId}/notes")
    ResponseEntity<NoteResponse> addNote(
            @PathVariable UUID leadId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody CreateNoteRequest request) {
        member();
        LeadNoteRequests.Added added = noteRequests.add(leadId, request, idempotencyKey);
        return ResponseEntity.status(added.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(added.note());
    }

    @PostMapping("/notes/{noteId}/delete")
    ResponseEntity<Void> deleteNote(
            @PathVariable UUID noteId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        member();
        noteRequests.delete(noteId, idempotencyKey);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/leads/{leadId}/tasks")
    ResponseEntity<TaskResponse> openTask(
            @PathVariable UUID leadId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody CreateTaskRequest request) {
        member();
        LeadTaskRequests.Opened opened = taskRequests.open(leadId, request, idempotencyKey);
        return ResponseEntity.status(opened.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(opened.task());
    }

    @PostMapping("/tasks/{taskId}/complete")
    TaskResponse complete(
            @PathVariable UUID taskId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        member();
        return taskRequests.complete(taskId, idempotencyKey);
    }

    @PostMapping("/tasks/{taskId}/cancel")
    TaskResponse cancel(
            @PathVariable UUID taskId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        member();
        return taskRequests.cancel(taskId, idempotencyKey);
    }

    private static void member() {
        Role role = TenantScope.require().role();
        if (role != Role.ADMIN && role != Role.STAFF) {
            throw new IllegalStateException("Notes and tasks are for admins and staff only");
        }
    }
}
