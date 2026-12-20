package com.northstar.contacts.internal;

import com.northstar.contacts.InboundMessageType;
import com.northstar.contacts.MessageMedia;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link MessageMedia} (step 4.5a). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class MessageMediaService implements MessageMedia {

    private static final String INBOUND = """
            select id, type, provider_message_id, media_path from northstar.messages
            where tenant_id = ? and id = ? and direction = 'in'""";

    // Only a message with no file, and none that retention removed (its type and size stay), gets one.
    private static final String RECORD = """
            update northstar.messages set media_path = ?, media_mime_type = ?, media_bytes = ?
            where tenant_id = ? and id = ? and direction = 'in' and media_path is null and media_mime_type is null""";

    private final JdbcClient jdbc;

    MessageMediaService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<InboundMedia> inbound(UUID messageId) {
        Objects.requireNonNull(messageId, "messageId");
        return jdbc.sql(INBOUND)
                .param(systemTenant())
                .param(messageId)
                .query((row, n) -> new InboundMedia(
                        row.getObject("id", UUID.class),
                        InboundMessageType.valueOf(row.getString("type").toUpperCase(Locale.ROOT)),
                        row.getString("provider_message_id"),
                        row.getString("media_path")))
                .optional();
    }

    @Override
    public Recorded record(UUID messageId, String path, String mimeType, int bytes) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(mimeType, "mimeType");
        UUID tenant = systemTenant();
        int updated = jdbc.sql(RECORD)
                .param(path)
                .param(mimeType)
                .param(bytes)
                .param(tenant)
                .param(messageId)
                .update();
        if (updated == 1) return Recorded.RECORDED;
        return inbound(messageId).isPresent() ? Recorded.ALREADY_RECORDED : Recorded.NOT_FOUND;
    }

    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor stores a message's file");
        return context.tenantId();
    }
}
