package com.northstar.contacts.internal;

import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link ContactMessages} (steps 4.2, 4.3b, 4.5b, 4.5c and 4.8). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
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
            select m.id, m.direction = 'in' as from_client,
                   case when m.direction = 'in' then coalesce(m.sent_at, m.created_at) else m.created_at end as at,
                   m.type, coalesce(m.body, '') as text,
                   m.direction = 'in' and m.type in ('audio', 'image') as media,
                   m.media_path, mt.id is not null as media_read, mt.text as media_text
            from northstar.messages m
            left join northstar.media_texts mt on mt.tenant_id = m.tenant_id and mt.message_id = m.id
            where m.tenant_id = ? and m.conversation_id = ? and m.created_at >= ?
              and m.status is distinct from 'failed' and (m.lead_id is null or m.lead_id = ?)
            order by m.created_at desc, m.id desc
            limit ?""";

    // The latest of each kind, in the inbox's order (messages_inbox): by when it was stored, then the ID.
    private static final String LATEST_CLIENT_TURN = """
            select id, created_at from northstar.messages
            where tenant_id = ? and conversation_id = ? and direction = 'in'
              and type in ('text', 'interactive', 'location', 'audio', 'image')
            order by created_at desc, id desc
            limit 1""";

    private static final String LATEST_CLIENT_TEXT = """
            select coalesce(body, '') from northstar.messages
            where tenant_id = ? and conversation_id = ? and direction = 'in' and type = 'text'
            order by created_at desc, id desc
            limit 1""";

    private static final String LATEST_STAFF = """
            select id, created_at from northstar.messages
            where tenant_id = ? and conversation_id = ? and sender_type = 'staff'
            order by created_at desc, id desc
            limit 1""";

    // Each conversation with its time, then whether a member's message reached WhatsApp in it since then
    // (messages_staff_by_conversation). The arrays come as texts, as JdbcClient binds them.
    static final String MEMBER_MESSAGE_SINCE = """
            select x.conversation_id
            from unnest(cast(? as uuid[]), cast(? as timestamptz[])) as x(conversation_id, since)
            where exists (
              select from northstar.messages m
              where m.tenant_id = ? and m.conversation_id = x.conversation_id and m.sender_type = 'staff'
                and m.status in ('sent', 'delivered', 'read') and m.created_at >= x.since)""";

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
    public Set<UUID> withMemberMessageSince(Map<UUID, Instant> sinceByConversation) {
        Objects.requireNonNull(sinceByConversation, "sinceByConversation");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Only members read whether a member has written");
        }
        if (sinceByConversation.isEmpty()) return Set.of();
        List<Map.Entry<UUID, Instant>> entries = List.copyOf(sinceByConversation.entrySet());
        return new HashSet<>(jdbc.sql(MEMBER_MESSAGE_SINCE)
                .param(entries.stream().map(e -> e.getKey().toString()).toArray(String[]::new))
                .param(entries.stream()
                        .map(e -> Objects.requireNonNull(e.getValue(), "since").toString())
                        .toArray(String[]::new))
                .param(context.tenantId())
                .query(UUID.class)
                .list());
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

    @Override
    public Optional<String> latestClientText(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem())
            throw new IllegalStateException("Only the system actor reads the client's latest text");
        return jdbc.sql(LATEST_CLIENT_TEXT)
                .param(context.tenantId())
                .param(conversationId)
                .query(String.class)
                .optional();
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
                        rs.getString("type"),
                        rs.getString("text"),
                        rs.getBoolean("media")
                                ? new Media(
                                        rs.getString("media_path"),
                                        rs.getBoolean("media_read"),
                                        rs.getString("media_text"))
                                : null))
                .list();
    }
}
