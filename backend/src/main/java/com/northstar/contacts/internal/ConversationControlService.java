package com.northstar.contacts.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.contacts.ConversationControl;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link ConversationControl} (step 2.9c). Native SQL with bind parameters and an explicit tenant filter on top of RLS
 * (D7); conversations_staff_assigned keeps a staff member to their own conversations, so another member's is not
 * found, as another tenant's is. MANDATORY: it joins the caller's transaction, in which the caller then cancels the
 * automated sends, so the take over and the cancellations commit together.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ConversationControlService implements ConversationControl {

    // The contact first, shared, as every path that touches a conversation's messages takes it (OutboundMessages).
    private static final String LOCK_CONTACT = """
            select ct.id
            from northstar.conversations c
            join northstar.contacts ct on ct.tenant_id = c.tenant_id and ct.id = c.contact_id
            where c.tenant_id = ? and c.id = ?
            for share of ct""";

    private static final String LOCK_CONVERSATION = """
            select taken_over_by_membership_id, taken_over_at
            from northstar.conversations
            where tenant_id = ? and id = ?
            for no key update""";

    private static final String TAKE_OVER = """
            update northstar.conversations
            set automation_paused = true, taken_over_by_membership_id = ?, taken_over_at = now()
            where tenant_id = ? and id = ? and taken_over_at is null
            returning taken_over_at""";

    private static final String AUTOMATION_PAUSED = """
            select automation_paused from northstar.conversations where tenant_id = ? and id = ?""";

    private static final String LOCK_ENGINE_CONTACT = """
            select id from northstar.contacts where tenant_id = ? and id = ? for share""";

    private static final String LOCK_ENGINE_CONVERSATION = """
            select id from northstar.conversations where tenant_id = ? and id = ? and contact_id = ? for no key update""";

    // A take over (taken_over_at set) keeps automation paused when the lead leaves Needs Human
    // (conversations_taken_over_is_paused).
    private static final String MARK_NEEDS_HUMAN = """
            update northstar.conversations
            set needs_human = true, automation_paused = true
            where tenant_id = ? and id = ? and not (needs_human and automation_paused)""";

    private static final String CLEAR_NEEDS_HUMAN = """
            update northstar.conversations
            set needs_human = false, automation_paused = (taken_over_at is not null)
            where tenant_id = ? and id = ? and needs_human""";

    private static final String REASSIGN = """
            update northstar.conversations
            set assigned_membership_id = ?
            where tenant_id = ? and id = ? and assigned_membership_id is distinct from ?""";

    private static final String HAND_BACK = """
            update northstar.conversations
            set automation_paused = false, taken_over_by_membership_id = null, taken_over_at = null
            where tenant_id = ? and id = ? and taken_over_at is not null""";

    // The sends a take over cancels: the conversation's outbound messages from the system or the AI still queued.
    // A staff member's are left alone.
    private static final String QUEUED_AUTOMATED = """
            select id from northstar.messages
            where tenant_id = ? and conversation_id = ? and direction = 'out' and status = 'queued'
              and sender_type in ('system', 'ai')
            order by id""";

    private final JdbcClient jdbc;
    private final TenantDirectory directory;

    ConversationControlService(JdbcClient jdbc, TenantDirectory directory) {
        this.jdbc = jdbc;
        this.directory = directory;
    }

    @Override
    public TakeOver takeOver(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        UUID tenant = memberTenant();
        UUID member = directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        UUID contact = lock(tenant, conversationId);
        State before = state(tenant, conversationId);
        if (before.takenOverAt() != null) {
            return new TakeOver(conversationId, contact, false, before.takenOverBy(), before.takenOverAt(), List.of());
        }
        OffsetDateTime at = jdbc.sql(TAKE_OVER)
                .param(member)
                .param(tenant)
                .param(conversationId)
                .query(OffsetDateTime.class)
                .single();
        List<UUID> queued = jdbc.sql(QUEUED_AUTOMATED)
                .param(tenant)
                .param(conversationId)
                .query(UUID.class)
                .list();
        return new TakeOver(conversationId, contact, true, member, at.toInstant(), queued);
    }

    @Override
    public HandBack handBack(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        UUID tenant = memberTenant();
        UUID contact = lock(tenant, conversationId);
        State before = state(tenant, conversationId);
        if (before.takenOverAt() == null) return new HandBack(conversationId, contact, false, null);
        jdbc.sql(HAND_BACK).param(tenant).param(conversationId).update();
        return new HandBack(conversationId, contact, true, before.takenOverAt());
    }

    /** The take over as it stands, read under the conversation's lock. */
    private record State(UUID takenOverBy, Instant takenOverAt) {}

    /** Takes the contact's shared lock, then the conversation's; returns the contact. */
    private UUID lock(UUID tenant, UUID conversationId) {
        Optional<UUID> contact = jdbc.sql(LOCK_CONTACT)
                .param(tenant)
                .param(conversationId)
                .query(UUID.class)
                .optional();
        return contact.orElseThrow(() -> new NotFoundException("conversation", conversationId));
    }

    private State state(UUID tenant, UUID conversationId) {
        return jdbc.sql(LOCK_CONVERSATION)
                .param(tenant)
                .param(conversationId)
                .query((row, n) -> {
                    OffsetDateTime at = row.getObject("taken_over_at", OffsetDateTime.class);
                    return new State(
                            row.getObject("taken_over_by_membership_id", UUID.class),
                            at == null ? null : at.toInstant());
                })
                .single();
    }

    @Override
    public boolean automationPaused(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        return jdbc.sql(AUTOMATION_PAUSED)
                .param(TenantScope.require().tenantId())
                .param(conversationId)
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new NotFoundException("conversation", conversationId));
    }

    @Override
    public void lockForEngine(UUID contactId, UUID conversationId) {
        Objects.requireNonNull(contactId, "contactId");
        UUID tenant = systemOrAdminTenant();
        jdbc.sql(LOCK_ENGINE_CONTACT)
                .param(tenant)
                .param(contactId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("A lead's contact is in its tenant (foreign key)"));
        if (conversationId == null) return;
        jdbc.sql(LOCK_ENGINE_CONVERSATION)
                .param(tenant)
                .param(conversationId)
                .param(contactId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("A lead's conversation is its contact's (foreign key)"));
    }

    @Override
    public boolean markNeedsHuman(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        return jdbc.sql(MARK_NEEDS_HUMAN)
                        .param(systemTenant())
                        .param(conversationId)
                        .update()
                == 1;
    }

    @Override
    public boolean clearNeedsHuman(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        return jdbc.sql(CLEAR_NEEDS_HUMAN)
                        .param(systemOrAdminTenant())
                        .param(conversationId)
                        .update()
                == 1;
    }

    @Override
    public boolean reassign(UUID conversationId, UUID membershipId) {
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(membershipId, "membershipId");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new IllegalStateException("Only an admin reassigns a conversation");
        return jdbc.sql(REASSIGN)
                        .param(membershipId)
                        .param(context.tenantId())
                        .param(conversationId)
                        .param(membershipId)
                        .update()
                == 1;
    }

    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("The engine locks and flags as the system actor");
        return context.tenantId();
    }

    private static UUID systemOrAdminTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem() && context.role() != Role.ADMIN) {
            throw new IllegalStateException("The engine's locks and flags are the system actor's or an admin's");
        }
        return context.tenantId();
    }

    private static UUID memberTenant() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Conversations are taken over and handed back by admins and staff only");
        }
        return context.tenantId();
    }
}
