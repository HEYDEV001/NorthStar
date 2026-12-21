package com.northstar.integrations.internal;

import com.northstar.contacts.InboundMessageType;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.Actions;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.NewAction;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Queues the download of an inbound voice note or image (step 4.5a, W4; integration-specs.md section 2, How step 4.5a
 * downloads and stores media): one {@value WhatsAppMediaDownloadHandler#TYPE} action per message, key
 * {@value #KEY_PREFIX}{@code <message ID>}, so a replay creates nothing new (P1). Automatic and never reviewed: it
 * messages no one. Runs in the inbound job's transaction, as the system actor, so the action exists exactly when the
 * message does; its job is queued once that transaction commits. Messages of any other kind queue nothing.
 */
@Component
class WhatsAppMediaDownloads {

    static final String KEY_PREFIX = EngineEvents.MEDIA_DOWNLOAD_KEY;

    private final Actions actions;

    WhatsAppMediaDownloads(Actions actions) {
        this.actions = actions;
    }

    /** Queues the message's download if it is a voice note or an image; true if one is queued (new or already there). */
    boolean queue(UUID messageId, InboundMessageType type) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(type, "type");
        if (!WhatsAppMediaRules.downloads(type)) return false;
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Media downloads are queued by the system actor");
        actions.create(new NewAction(
                WhatsAppMediaDownloadHandler.TYPE,
                KEY_PREFIX + messageId,
                ActionMode.AUTOMATIC,
                ActionApproval.NONE,
                WhatsAppMediaDownloadHandler.payloadFor(messageId),
                null,
                null,
                null));
        return true;
    }
}
