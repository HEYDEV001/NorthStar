package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.Attention;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The needs-attention list's paging cursor (step 3.8a): opaque to clients, base64url of a version, this list's scope,
 * and the position of the last item of the page before (its time to the microsecond, as Postgres stores it, its kind,
 * and its ID). Built like the inbox's ({@link InboxCursor}), with the kind added, as two items of different kinds can
 * share a time (and a failed {@code message.status} event is both a delivery failure and, if the engine failed it, a
 * failed event). It holds a time, a fixed code and an ID only, nothing a client could not already see.
 *
 * <p>Anything this class did not issue is 400 {@value InboxCursor#INVALID}; the error never repeats the cursor.
 */
final class AttentionCursor {

    private static final String SCOPE = "attention";

    private static final Pattern DECODED =
            Pattern.compile("v1\\|attention\\|(0|[1-9][0-9]{0,17})\\|([a-z_]{1,40})\\|([0-9a-f-]{36})");

    /** The latest time a cursor may name: the end of year 9999, well inside what Postgres's timestamptz holds. */
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59.999999Z");

    private AttentionCursor() {}

    /** The cursor for the page after this position, or null when there is none. */
    static String encode(Attention.Position next) {
        if (next == null) return null;
        String text = String.join(
                "|",
                "v1",
                SCOPE,
                Long.toString(ChronoUnit.MICROS.between(Instant.EPOCH, next.at())),
                next.kind().code(),
                next.id().toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.US_ASCII));
    }

    /** The position a cursor names; null (the first page) when there is no cursor. */
    static Attention.Position decode(String cursor) {
        if (cursor == null) return null;
        String text;
        try {
            text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
        } catch (IllegalArgumentException notBase64) {
            throw invalid();
        }
        Matcher parts = DECODED.matcher(text);
        if (!parts.matches()) throw invalid();
        Instant at = Instant.EPOCH.plus(Long.parseLong(parts.group(1)), ChronoUnit.MICROS);
        if (at.isAfter(LATEST)) throw invalid();
        Attention.Kind kind = Attention.Kind.of(parts.group(2)).orElseThrow(AttentionCursor::invalid);
        UUID id;
        try {
            id = UUID.fromString(parts.group(3));
        } catch (IllegalArgumentException notUuid) {
            throw invalid();
        }
        if (!id.toString().equals(parts.group(3))) throw invalid();
        return new Attention.Position(at, kind, id);
    }

    private static BadRequestException invalid() {
        return new BadRequestException(
                InboxCursor.INVALID, "This cursor cannot be used here; start again from the first page");
    }
}
