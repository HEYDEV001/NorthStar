package com.northstar.contacts.internal;

import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.TenantScope;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link ContactMessages} (step 4.2). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ContactMessagesService implements ContactMessages {

    private static final String CLIENT_MESSAGE = """
            select exists (
              select from northstar.messages
              where tenant_id = ? and conversation_id = ? and id = ? and direction = 'in' and sender_type = 'contact')""";

    private final JdbcClient jdbc;

    ContactMessagesService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean isClientMessage(UUID conversationId, UUID messageId) {
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(messageId, "messageId");
        return Boolean.TRUE.equals(jdbc.sql(CLIENT_MESSAGE)
                .param(TenantScope.require().tenantId())
                .param(conversationId)
                .param(messageId)
                .query(Boolean.class)
                .single());
    }
}
