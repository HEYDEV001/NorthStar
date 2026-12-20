package com.northstar.integrations.internal;

import com.northstar.contacts.InboundMessageType;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Where an inbound voice note or image is at Meta (step 4.5a): its media ID and the business number it came to, read
 * from the stored webhook slice of its message ({@code message:<wamid>}), as step 2.4b left them there rather than in
 * the message (integration-specs.md section 2, Webhooks). Native SQL with an explicit tenant filter on top of RLS (D7),
 * as the system actor, MANDATORY: it joins the caller's transaction. Nothing here logs.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class WhatsAppMediaSlices {

    static final String MEDIA_EXPIRED = "media_expired";

    private static final String SLICE = """
            select payload::text from northstar.webhook_events
            where tenant_id = ? and provider = ? and provider_event_id = ?""";

    /** Meta's media IDs and phone number IDs are digits; anything else would change the request's path or query. */
    private static final Pattern DIGITS = Pattern.compile("\\d{1,64}");

    private final JdbcClient jdbc;

    WhatsAppMediaSlices(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Where the file is, or the permanent code that says why it cannot be found. */
    sealed interface Found permits Reference, Missing {}

    /**
     * The media ID, the number it came to, and Meta's {@code mime_type} and {@code sha256} from the webhook (null when
     * absent). toString shows none of them.
     */
    record Reference(String mediaId, String phoneNumberId, String webhookMimeType, String webhookSha256)
            implements Found {

        @Override
        public String toString() {
            return "Reference[]";
        }
    }

    /** {@value #MEDIA_EXPIRED} (the payload is gone) or {@code payload_invalid} (no usable media ID in it). */
    record Missing(String code) implements Found {}

    Found find(String wamid, InboundMessageType kind) {
        Objects.requireNonNull(wamid, "wamid");
        Optional<String> payload = jdbc.sql(SLICE)
                .param(systemTenant())
                .param(WhatsAppWebhookIntake.PROVIDER)
                .param(WhatsAppInboundMessage.MESSAGE_EVENT_PREFIX + wamid)
                .query(String.class)
                .optional();
        if (payload.isEmpty()) return new Missing(MEDIA_EXPIRED);
        return parse(payload.get(), kind);
    }

    /** The slice's media: a payload that retention has emptied (no {@code entry}) has expired. */
    static Found parse(String payloadJson, InboundMessageType kind) {
        JsonNode root;
        try {
            root = payloadJson == null ? null : ProviderJson.MAPPER.readTree(payloadJson);
        } catch (JacksonException e) {
            return new Missing(WhatsAppInboundMessage.PAYLOAD_INVALID); // the exception quotes the input: never logged
        }
        if (root == null || !root.isObject() || !root.has("entry")) return new Missing(MEDIA_EXPIRED);
        JsonNode value = root.path("entry").path(0).path("changes").path(0).path("value");
        JsonNode media = value.path("messages").path(0).path(kind.code());
        String mediaId = text(media.path("id"));
        String phoneNumberId = text(value.path("metadata").path("phone_number_id"));
        if (mediaId == null
                || !DIGITS.matcher(mediaId).matches()
                || phoneNumberId == null
                || !DIGITS.matcher(phoneNumberId).matches()) {
            return new Missing(WhatsAppInboundMessage.PAYLOAD_INVALID);
        }
        return new Reference(mediaId, phoneNumberId, text(media.path("mime_type")), text(media.path("sha256")));
    }

    private static String text(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }

    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Media is downloaded by the system actor");
        return context.tenantId();
    }
}
