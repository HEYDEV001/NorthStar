package com.northstar.contacts.internal;

import com.northstar.contacts.MediaTexts;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link MediaTexts} (step 4.5b). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class MediaTextsService implements MediaTexts {

    private static final Pattern REASON = Pattern.compile("[a-z0-9_]{1,64}");

    // The kind follows the message's own type, and only a client's voice note or image has a row at all.
    private static final String INSERT = """
            insert into northstar.media_texts (tenant_id, message_id, kind, text, reason, model)
            select m.tenant_id, m.id, case m.type when 'audio' then 'transcript' else 'description' end,
                   cast(? as text), cast(? as text), cast(? as text)
            from northstar.messages m
            where m.tenant_id = ? and m.id = ? and m.direction = 'in' and m.type in ('audio', 'image')
            on conflict (tenant_id, message_id) do nothing""";

    private final JdbcClient jdbc;

    MediaTextsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean saveText(UUID messageId, String text, String model) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(model, "model");
        if (text.isBlank() || text.codePointCount(0, text.length()) > MAX_TEXT) {
            throw new IllegalArgumentException("A media text is 1 to 10,000 characters, not blank");
        }
        return insert(messageId, text, null, model);
    }

    @Override
    public boolean saveReason(UUID messageId, String reason) {
        if (reason == null || !REASON.matcher(reason).matches()) {
            throw new IllegalArgumentException("Why media has no text is a fixed code");
        }
        return insert(messageId, null, reason, null);
    }

    private boolean insert(UUID messageId, String text, String reason, String model) {
        Objects.requireNonNull(messageId, "messageId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor saves what the AI read");
        return jdbc.sql(INSERT)
                        .param(text)
                        .param(reason)
                        .param(model)
                        .param(context.tenantId())
                        .param(messageId)
                        .update()
                == 1;
    }
}
