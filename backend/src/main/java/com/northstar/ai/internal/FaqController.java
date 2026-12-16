package com.northstar.ai.internal;

import com.northstar.ai.internal.FaqEditor.Written;
import com.northstar.ai.internal.FaqEntryRequests.CreateFaqEntryRequest;
import com.northstar.ai.internal.FaqEntryRequests.UpdateFaqEntryRequest;
import com.northstar.tenancy.IdempotencyKeyHeader;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The business's FAQ (step 4.3a; workflow-spec.md section 11), for admins only: staff get 403 {@code admin_only} before
 * a key is looked at, and another business's entry is a 404 like a missing one (P9).
 *
 * <p>Both writes need an {@value IdempotencyKeyHeader#NAME} header (P21; {@link FaqEditor}). There is no delete: an
 * entry is deactivated.
 */
@RestController
class FaqController {

    private final FaqEditor editor;

    FaqController(FaqEditor editor) {
        this.editor = editor;
    }

    record FaqEntriesResponse(List<FaqEntryView> items) {}

    @GetMapping("/faq-entries")
    FaqEntriesResponse list() {
        return new FaqEntriesResponse(editor.list());
    }

    /** 201 the new entry, active; 200 the same entry when the same request comes again. */
    @PostMapping("/faq-entries")
    ResponseEntity<FaqEntryView> create(
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody CreateFaqEntryRequest request) {
        FaqEditor.requireAdmin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Adding an FAQ entry");
        CreateFaqEntryRequest entry = request.checked();
        Written written = editor.create(entry.question(), entry.answer(), key);
        return ResponseEntity.status(written.first() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(written.entry());
    }

    /** Saves the whole entry: its text, and whether it is active. */
    @PutMapping("/faq-entries/{faqEntryId}")
    FaqEntryView update(
            @PathVariable UUID faqEntryId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody UpdateFaqEntryRequest request) {
        FaqEditor.requireAdmin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Saving an FAQ entry");
        UpdateFaqEntryRequest entry = request.checked();
        return editor.update(faqEntryId, entry.question(), entry.answer(), entry.isActive(), key)
                .entry();
    }
}
