package com.northstar.tenancy.internal;

import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.internal.ReplyLanguage.ReplyLanguageResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Whether the business replies in the client's language (step 4.5c, W5; workflow-spec.md section 11), for admins only:
 * staff get 403 {@code admin_only} before the key is looked at. It needs an {@value IdempotencyKeyHeader#NAME} header
 * (P21) and answers 200 with the setting as it is after the request. The business is the caller's own: the request
 * names none.
 */
@RestController
class ReplyLanguageController {

    private final ReplyLanguage replyLanguage;

    ReplyLanguageController(ReplyLanguage replyLanguage) {
        this.replyLanguage = replyLanguage;
    }

    @PutMapping("/business/reply-language")
    ReplyLanguageResponse set(
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody ReplyLanguageRequest request) {
        return replyLanguage.set(request.replyInClientLanguage(), idempotencyKey);
    }
}
