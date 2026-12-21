package com.northstar.integrations.internal;

import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.integrations.CalendarConnections;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.NewAction;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Connecting a Google calendar, the API's part (step 6.2a; integration-specs.md section 4):
 *
 * <ul>
 *   <li>{@link #start}: a member starts connecting their own calendar, an admin the business's (403 {@code admin_only}
 *       for staff). A calendar that has a connection is a 409 {@code calendar_already_connected} (reconnecting is step
 *       6.2b). The attempt holds the state's SHA-256 and the PKCE verifier; the answer holds Google's URL with the state
 *       and the challenge, never the verifier;
 *   <li>{@link #complete}: the member posts the state and the code. Only their own open, unexpired state, in this
 *       business, completes, and a business attempt only while they are an admin; anything else is one 404. The code
 *       is stored on the attempt and a {@value GoogleConnectHandler#TYPE} action created, in one transaction, so only
 *       the worker, which holds the client secret, exchanges it;
 *   <li>{@link #attempt} and {@link #connection}: what came of it.
 * </ul>
 *
 * <p>Logs carry attempt, action and connection IDs and fixed codes only; never a state, code, verifier or URL.
 */
@Service
class GoogleConnect {

    private static final Logger log = LoggerFactory.getLogger(GoogleConnect.class);

    static final String TABLE = "google_connect_attempts";
    static final String REQUESTED = "calendar.connect_requested";

    /** Whose calendar: the member's own, or the business's. */
    enum Target {
        MEMBER("member"),
        BUSINESS("business");

        private final String value;

        Target(String value) {
            this.value = value;
        }

        String value() {
            return value;
        }
    }

    /** A started attempt. The URL carries the one-time state, so the record never prints it. */
    record StartView(UUID attemptId, String authorizationUrl, Instant expiresAt) {
        @Override
        public String toString() {
            return "StartView[attemptId=" + attemptId + "]";
        }
    }

    record CompletedView(UUID attemptId, String status) {}

    record AttemptView(
            UUID attemptId, String target, String status, String resultCode, UUID connectionId, Instant createdAt) {}

    /** A calendar's connection; status {@value #NOT_CONNECTED} when it has none. */
    record ConnectionView(
            String target,
            String status,
            UUID connectionId,
            Instant lastSyncedAt,
            String lastErrorCode,
            Instant lastErrorAt) {}

    static final String NOT_CONNECTED = "not_connected";

    private final GoogleOAuthSettings settings;
    private final GoogleConnectAttempts attempts;
    private final CalendarConnections connections;
    private final Actions actions;
    private final TenantDirectory directory;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    GoogleConnect(
            GoogleOAuthSettings settings,
            GoogleConnectAttempts attempts,
            CalendarConnections connections,
            Actions actions,
            TenantDirectory directory,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        this.settings = settings;
        this.attempts = attempts;
        this.connections = connections;
        this.actions = actions;
        this.directory = directory;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    StartView start(Target target) {
        requireRoleFor(target);
        if (!settings.configured()) throw new GoogleNotConfiguredException();
        UUID me = currentMember();
        UUID calendar = target == Target.MEMBER ? me : null;
        String state = OAuthValues.randomToken();
        String verifier = OAuthValues.randomToken();
        GoogleConnectAttempts.Started started = transactions.execute(status -> {
            if (connections.find(calendar).isPresent()) {
                throw new ConflictException("calendar_already_connected", "This calendar is already connected");
            }
            return attempts.start(me, calendar, OAuthValues.sha256Hex(state), verifier);
        });
        log.info(
                "google_connect.started attempt_id={} target={} replaced={}",
                started.id(),
                target.value(),
                started.replaced());
        return new StartView(
                started.id(),
                settings.authorizationUrl(state, OAuthValues.challenge(verifier))
                        .toString(),
                started.expiresAt());
    }

    CompletedView complete(String state, String code) {
        TenantContext context = TenantScope.require();
        if (!settings.configured()) throw new GoogleNotConfiguredException();
        UUID me = currentMember();
        UUID attemptId = transactions.execute(status -> {
            GoogleConnectAttempts.OpenState open =
                    attempts.lockOpenState(OAuthValues.sha256Hex(state)).orElseThrow(GoogleConnect::badState);
            // RLS shows a member only their own attempts, and the business's only to admins; checked here too.
            if (!open.membershipId().equals(me)) throw badState();
            if (open.targetMembershipId() == null && context.role() != Role.ADMIN) throw badState();
            ActionView action = actions.create(new NewAction(
                            GoogleConnectHandler.TYPE,
                            GoogleConnectHandler.TYPE + ":" + open.id(),
                            ActionMode.AUTOMATIC,
                            ActionApproval.NONE,
                            GoogleConnectHandler.payloadFor(open.id()),
                            null,
                            null,
                            null))
                    .action();
            attempts.receiveCode(open.id(), code, action.id());
            audit.record(REQUESTED, TABLE, open.id());
            return open.id();
        });
        log.info("google_connect.code_received attempt_id={}", attemptId);
        return new CompletedView(attemptId, GoogleConnectAttempts.CODE_RECEIVED);
    }

    AttemptView attempt(UUID attemptId) {
        TenantScope.require();
        return readOnly.execute(status -> attempts.find(attemptId)
                .map(attempt -> new AttemptView(
                        attempt.id(),
                        attempt.targetMembershipId() == null ? Target.BUSINESS.value() : Target.MEMBER.value(),
                        attempt.status(),
                        attempt.resultCode(),
                        attempt.connectionId(),
                        attempt.createdAt()))
                .orElseThrow(() -> new NotFoundException("google_connect_attempt", attemptId)));
    }

    ConnectionView connection(Target target) {
        requireRoleFor(target);
        UUID calendar = target == Target.MEMBER ? currentMember() : null;
        return readOnly.execute(status -> connections
                .find(calendar)
                .map(found -> new ConnectionView(
                        target.value(),
                        found.status(),
                        found.id(),
                        found.lastSyncedAt(),
                        found.lastErrorCode(),
                        found.lastErrorAt()))
                .orElseGet(() -> new ConnectionView(target.value(), NOT_CONNECTED, null, null, null, null)));
    }

    /** Only an admin connects, or reads, the business's calendar. */
    private static void requireRoleFor(Target target) {
        if (target == Target.BUSINESS && TenantScope.require().role() != Role.ADMIN) {
            throw new ForbiddenException("admin_only", "Only an admin can do this");
        }
    }

    private UUID currentMember() {
        return directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
    }

    /** Every state that cannot complete gets this one answer, so none can be told from another (P9). */
    private static NotFoundException badState() {
        return new NotFoundException("google_connect_state", null);
    }
}
