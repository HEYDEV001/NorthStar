package com.northstar.integrations.internal;

import com.northstar.integrations.CalendarConnections;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.workflow.ActionHandler;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.RetryPolicy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exchanges the code of a Google connect (step 6.2a; integration-specs.md section 4), as the worker's system actor in
 * the attempt's tenant:
 *
 * <ol>
 *   <li>takes the attempt's code and verifier and clears both in one transaction ({@link GoogleConnectAttempts#claim}),
 *       so the code is sent at most once and a second run finds nothing to do (P1). A code past its 10 minutes fails as
 *       {@value GoogleConnectAttempts#CODE_EXPIRED};
 *   <li>exchanges it at Google outside any transaction. A refusal fails the attempt and the action, with no retry, as
 *       the code is gone: retryable answers as {@value #GOOGLE_UNAVAILABLE}, others with the adapter's code;
 *   <li>refuses a grant that is not exactly the two scopes, or has no refresh token, or whose calendar was connected
 *       meanwhile, or whose member is no longer active (or no longer an admin, for the business's): the token is revoked
 *       at Google, nothing is stored, and the action succeeds with the reason, unless the revoke fails
 *       ({@value #REVOKE_FAILED});
 *   <li>otherwise stores the refresh token through the worker's credential store, under an ID derived from the action,
 *       and creates the connection through {@link CalendarConnections}. The access token is dropped.
 * </ol>
 *
 * <p>Logs and audit entries carry attempt, action and connection IDs and fixed codes only: never the code, verifier,
 * tokens or the client secret.
 */
@Component
class GoogleConnectHandler implements ActionHandler {

    private static final Logger log = LoggerFactory.getLogger(GoogleConnectHandler.class);

    static final String TYPE = "google.calendar_connect";

    /** One attempt: the code is cleared as the worker takes it, so there is nothing to retry with. */
    static final RetryPolicy RETRIES = RetryPolicy.of();

    /** An exchange and a revoke at 15 seconds each at most ({@link GoogleConfiguration}), well under the lease. */
    static final Duration TIMEOUT = Duration.ofSeconds(45);

    static final String PROVIDER = "google";
    static final String CONNECTED = "calendar.connected";
    static final String FAILED = "calendar.connect_failed";

    static final String ATTEMPT_NOT_FOUND = "attempt_not_found";
    static final String GOOGLE_UNAVAILABLE = "google_unavailable";
    static final String SCOPES_MISSING = "scopes_missing";
    static final String SCOPES_UNEXPECTED = "scopes_unexpected";
    static final String REFRESH_TOKEN_MISSING = "refresh_token_missing";
    static final String ALREADY_CONNECTED = "already_connected";
    static final String MEMBERSHIP_INACTIVE = "membership_inactive";
    static final String CONNECTION_NOT_STORED = "connection_not_stored";
    static final String CREDENTIAL_STORE_UNAVAILABLE = "credential_store_unavailable";
    static final String REVOKE_FAILED = "google_revoke_failed";

    private static final String PAYLOAD_ATTEMPT_ID = "attemptId";
    private static final JsonMapper PAYLOAD_JSON = JsonMapper.builder().build();

    private final GoogleConnectAttempts attempts;
    private final CalendarConnections connections;
    private final TenantDirectory directory;
    private final AuditTrail audit;
    private final GoogleCalendars google;
    private final ObjectProvider<CredentialStore> credentials;
    private final TransactionTemplate transactions;

    /**
     * The credential store exists only on the worker, but every process builds this handler: creating the action reads
     * its {@link #recipient()}. Only the worker runs it.
     */
    GoogleConnectHandler(
            GoogleConnectAttempts attempts,
            CalendarConnections connections,
            TenantDirectory directory,
            AuditTrail audit,
            GoogleCalendars google,
            ObjectProvider<CredentialStore> credentials,
            PlatformTransactionManager transactionManager) {
        this.attempts = attempts;
        this.connections = connections;
        this.directory = directory;
        this.audit = audit;
        this.google = google;
        this.credentials = credentials;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** The action's payload: the attempt's ID only, never the code. */
    static String payloadFor(UUID attemptId) {
        return "{\"" + PAYLOAD_ATTEMPT_ID + "\": \"" + attemptId + "\"}";
    }

    /** The stored credential's ID, derived from the action, so running the same action twice stores one row. */
    static UUID credentialIdFor(UUID actionId) {
        return UUID.nameUUIDFromBytes((TYPE + "/credential/" + actionId).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** A connect messages nobody, so an opt-out never touches it. */
    @Override
    public ActionRecipient recipient() {
        return ActionRecipient.NONE;
    }

    @Override
    public RetryPolicy retryPolicy() {
        return RETRIES;
    }

    @Override
    public Duration timeout() {
        return TIMEOUT;
    }

    @Override
    public ActionOutcome execute(ActionRequest request) {
        UUID attemptId = attemptId(request.payloadJson());
        CredentialStore store = credentials.getIfAvailable();
        if (store == null) {
            log.error("google_connect.failed attempt_id={} code={}", attemptId, CREDENTIAL_STORE_UNAVAILABLE);
            return ActionOutcome.permanent(CREDENTIAL_STORE_UNAVAILABLE);
        }
        GoogleConnectAttempts.Claim claim = transactions.execute(status -> {
            GoogleConnectAttempts.Claim taken = attempts.claim(attemptId);
            if (taken instanceof GoogleConnectAttempts.CodeExpired) {
                auditFailure(attemptId, GoogleConnectAttempts.CODE_RECEIVED, GoogleConnectAttempts.CODE_EXPIRED);
            }
            return taken;
        });
        return switch (claim) {
            case GoogleConnectAttempts.Missing missing -> {
                log.warn("google_connect.attempt_missing attempt_id={} action_id={}", attemptId, request.actionId());
                yield ActionOutcome.permanent(ATTEMPT_NOT_FOUND);
            }
            case GoogleConnectAttempts.NotWaiting notWaiting -> {
                log.info("google_connect.not_waiting attempt_id={} status={}", attemptId, notWaiting.status());
                yield ActionOutcome.succeeded(result(attemptId, notWaiting.status(), null));
            }
            case GoogleConnectAttempts.CodeExpired expired -> {
                log.warn("google_connect.failed attempt_id={} code={}", attemptId, GoogleConnectAttempts.CODE_EXPIRED);
                yield ActionOutcome.permanent(GoogleConnectAttempts.CODE_EXPIRED);
            }
            case GoogleConnectAttempts.Claimed claimed -> exchange(request, claimed, store);
        };
    }

    private ActionOutcome exchange(
            ActionRequest request, GoogleConnectAttempts.Claimed claimed, CredentialStore store) {
        GoogleCalendars.Exchange exchange = google.exchange(claimed.code(), claimed.verifier());
        if (exchange instanceof GoogleCalendars.Refused refused) {
            String code = refused.failure().failureClass() == FailureClass.RETRYABLE
                    ? GOOGLE_UNAVAILABLE
                    : refused.failure().code();
            fail(claimed.id(), code);
            log.warn("google_connect.failed attempt_id={} code={}", claimed.id(), code);
            return ActionOutcome.permanent(code);
        }
        try (GoogleGrant grant = ((GoogleCalendars.Granted) exchange).grant()) {
            String refusal = refusalOf(grant);
            if (refusal == null) refusal = transactions.execute(status -> stillAllowed(claimed));
            if (refusal != null) return refuse(claimed.id(), grant, refusal);

            UUID credentialId = credentialIdFor(request.actionId());
            Optional<UUID> connection;
            try {
                store.insertIfAbsent(credentialId, PROVIDER, grant.refreshToken(), null);
                connection = transactions.execute(status -> {
                    Optional<UUID> created = connections.connect(claimed.targetMembershipId(), credentialId);
                    if (created.isPresent()) {
                        attempts.connected(claimed.id(), created.get());
                        audit.record(CONNECTED, "calendar_connections", created.get());
                    }
                    return created;
                });
            } catch (RuntimeException e) {
                // Nothing to retry with: revoke the grant, close the attempt, fail loudly. A credential stored before
                // the failure stays without a connection, holding a revoked token (step 6.2b's clean-up).
                log.error(
                        "google_connect.store_failed attempt_id={} credential_id={} error={}",
                        claimed.id(),
                        credentialId,
                        e.getClass().getSimpleName());
                Optional<ActionOutcome.Failed> revoked = google.revoke(grant.revocable());
                fail(claimed.id(), CONNECTION_NOT_STORED);
                return ActionOutcome.permanent(revoked.isPresent() ? REVOKE_FAILED : CONNECTION_NOT_STORED);
            }
            if (connection.isEmpty()) {
                // Connected by another attempt between the check and the insert: this grant is not needed.
                return refuse(claimed.id(), grant, ALREADY_CONNECTED);
            }
            log.info(
                    "google_connect.connected attempt_id={} connection_id={} credential_id={}",
                    claimed.id(),
                    connection.get(),
                    credentialId);
            return ActionOutcome.succeeded(result(claimed.id(), GoogleConnectAttempts.CONNECTED, connection.get()));
        }
    }

    /** Exactly the two scopes and a refresh token, or the reason why not. */
    private static String refusalOf(GoogleGrant grant) {
        Set<String> wanted = Set.copyOf(GoogleCalendars.SCOPES);
        if (!grant.scopes().containsAll(wanted)) return SCOPES_MISSING;
        Set<String> extra = new HashSet<>(grant.scopes());
        extra.removeAll(wanted);
        if (!extra.isEmpty()) return SCOPES_UNEXPECTED;
        if (grant.refreshToken() == null) return REFRESH_TOKEN_MISSING;
        return null;
    }

    /**
     * The member who connects is still active, and still an admin for the business's calendar, and the calendar has no
     * connection yet; otherwise the reason why not.
     */
    private String stillAllowed(GoogleConnectAttempts.Claimed claimed) {
        Optional<Role> role = directory.activeMemberRole(claimed.membershipId());
        if (role.isEmpty()) return MEMBERSHIP_INACTIVE;
        if (claimed.targetMembershipId() == null && role.get() != Role.ADMIN) return MEMBERSHIP_INACTIVE;
        if (connections.find(claimed.targetMembershipId()).isPresent()) return ALREADY_CONNECTED;
        return null;
    }

    /** Revokes the grant at Google and closes the attempt with the reason; the action succeeds unless the revoke failed. */
    private ActionOutcome refuse(UUID attemptId, GoogleGrant grant, String reason) {
        Optional<ActionOutcome.Failed> revokeFailure = google.revoke(grant.revocable());
        fail(attemptId, reason);
        if (revokeFailure.isPresent()) {
            log.error(
                    "google_connect.revoke_failed attempt_id={} reason={} code={}",
                    attemptId,
                    reason,
                    revokeFailure.get().code());
            return ActionOutcome.permanent(REVOKE_FAILED);
        }
        log.info("google_connect.refused attempt_id={} reason={}", attemptId, reason);
        return ActionOutcome.succeeded(result(attemptId, GoogleConnectAttempts.FAILED, null));
    }

    /** Fails the exchanging attempt with the reason, audited, in its own transaction. */
    private void fail(UUID attemptId, String reason) {
        transactions.executeWithoutResult(status -> {
            if (attempts.fail(attemptId, reason)) {
                auditFailure(attemptId, GoogleConnectAttempts.EXCHANGING, reason);
            }
        });
    }

    private void auditFailure(UUID attemptId, String from, String reason) {
        audit.recordChange(FAILED, GoogleConnect.TABLE, attemptId, from, GoogleConnectAttempts.FAILED, reason);
    }

    private static String result(UUID attemptId, String status, UUID connectionId) {
        return "{\"attemptId\": \"" + attemptId + "\", \"status\": \"" + status + "\""
                + (connectionId == null ? "" : ", \"connectionId\": \"" + connectionId + "\"") + "}";
    }

    private static UUID attemptId(String payloadJson) {
        JsonNode id = PAYLOAD_JSON.readTree(payloadJson).get(PAYLOAD_ATTEMPT_ID);
        if (id == null || !id.isString()) throw new IllegalArgumentException("The payload names no attempt");
        return UUID.fromString(id.stringValue());
    }
}
