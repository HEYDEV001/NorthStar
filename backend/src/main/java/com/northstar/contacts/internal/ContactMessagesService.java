package com.northstar.contacts.internal;

import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link ContactMessages} (steps 4.2 and 4.3b). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ContactMessagesService implements ContactMessages {

    private static final String CLIENT_MESSAGE = """
            select exists (
              select from northstar.messages
              where tenant_id = ? and conversation_id = ? and id = ? and direction = 'in' and sender_type = 'contact')""";

    // The inbox's order (messages_inbox). status is null on an inbound message.
    private static final String RECENT = """
            select id, direction = 'in' as from_client,
                   case when direction = 'in' then coalesce(sent_at, created_at) else created_at end as at,
                   coalesce(body, '') as text
            from northstar.messages
            where tenant_id = ? and conversation_id = ? and created_at >= ?
              and status is distinct from 'failed' and (lead_id is null or lead_id = ?)
            order by created_at desc, id desc
            limit ?""";

    // The latest of each kind, in the inbox's order (messages_inbox): by when it was stored, then the ID.
    private static final String LATEST_CLIENT_TURN = """
            select id, created_at from northstar.messages
            where tenant_id = ? and conversation_id = ? and direction = 'in' and type in ('text', 'interactive')
            order by created_at desc, id desc
            limit 1""";

    private static final String LATEST_STAFF = """
            select id, created_at from northstar.messages
            where tenant_id = ? and conversation_id = ? and sender_type = 'staff'
            order by created_at desc, id desc
            limit 1""";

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

    @Override
    public Activity activity(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reads a turn's timing");
        Optional<Latest> client = latest(context.tenantId(), conversationId, LATEST_CLIENT_TURN);
        Optional<Latest> staff = latest(context.tenantId(), conversationId, LATEST_STAFF);
        return new Activity(
                client.map(Latest::id).orElse(null),
                client.map(Latest::at).orElse(null),
                staff.map(Latest::id).orElse(null),
                staff.map(Latest::at).orElse(null));
    }

    private record Latest(UUID id, Instant at) {}

    private Optional<Latest> latest(UUID tenantId, UUID conversationId, String sql) {
        return jdbc.sql(sql)
                .param(tenantId)
                .param(conversationId)
                .query((rs, n) -> new Latest(
                        rs.getObject("id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    @Override
    public List<RecentMessage> recent(UUID conversationId, UUID leadId, Instant since, int limit) {
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(since, "since");
        if (limit < 1) throw new IllegalArgumentException("At least one message");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reads a turn's messages");
        return jdbc.sql(RECENT)
                .param(context.tenantId())
                .param(conversationId)
                .param(OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .param(leadId)
                .param(limit)
                .query((rs, n) -> new RecentMessage(
                        rs.getObject("id", UUID.class),
                        rs.getBoolean("from_client"),
                        rs.getObject("at", OffsetDateTime.class).toInstant(),
                        rs.getString("text")))
                .list();
    }
}
