package com.northstar.crm.internal;

import com.northstar.api.UnprocessableException;
import com.northstar.crm.internal.NoteTaskResponses.NoteResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.workflow.LeadNotes;
import com.northstar.workflow.NoteKind;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's notes through the API (step 3.9b, workflow-spec.md section 3): {@link LeadNotes} with the request's
 * Idempotency-Key (P21). The body is checked first (400), then the key, then, in one transaction, the key claimed and
 * the write. A refused write rolls back, keeping no key. Writing a note answers 201 with it, and a repeat 200 with the
 * note as it is now (422 {@code idempotency_key_reused} when the caller can no longer see it); deleting answers 204,
 * and a repeat 204 again. The same key with another request is 422 {@code idempotency_key_reused}.
 *
 * <p>Logs carry IDs and codes only, never the key or a note's text.
 */
@Service
class LeadNoteRequests {

    private static final Logger log = LoggerFactory.getLogger(LeadNoteRequests.class);

    private final RequestKeys requestKeys;
    private final LeadNotes notes;
    private final TransactionTemplate transactions;

    LeadNoteRequests(RequestKeys requestKeys, LeadNotes notes, PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.notes = notes;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** The note, and whether this request wrote it (false: a repeat). */
    record Added(NoteResponse note, boolean created) {}

    Added add(UUID leadId, CreateNoteRequest request, String idempotencyKey) {
        Objects.requireNonNull(leadId, "leadId");
        NoteKind kind = request.noteKind();
        String body = request.text();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Writing a note");
        String hash = RequestHash.of(RequestKeys.NOTE_CREATE, leadId.toString(), kind.code(), body);
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.NOTE_CREATE, key, hash, UUID.randomUUID())) {
                case RequestKeys.Reused reused -> throw keyReused(leadId, "add");
                case RequestKeys.Repeat repeat -> {
                    log.info("note.add_repeated note_id={}", repeat.targetId());
                    return notes.note(repeat.targetId())
                            .map(note -> new Added(NoteResponse.of(note), false))
                            .orElseThrow(() -> keyReused(leadId, "add"));
                }
                case RequestKeys.Claimed claimed -> {
                    return new Added(NoteResponse.of(notes.add(leadId, kind, body, claimed.targetId())), true);
                }
            }
        });
    }

    void delete(UUID noteId, String idempotencyKey) {
        Objects.requireNonNull(noteId, "noteId");
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Deleting a note");
        String hash = RequestHash.of(RequestKeys.NOTE_DELETE, noteId.toString());
        transactions.executeWithoutResult(status -> {
            switch (requestKeys.claim(RequestKeys.NOTE_DELETE, key, hash, noteId)) {
                case RequestKeys.Reused reused -> throw keyReused(noteId, "delete");
                case RequestKeys.Repeat repeat -> log.info("note.delete_repeated note_id={}", noteId);
                case RequestKeys.Claimed claimed -> notes.delete(noteId);
            }
        });
    }

    private static UnprocessableException keyReused(UUID id, String operation) {
        log.info("note.{}_refused id={} reason=idempotency_key_reused", operation, id);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
