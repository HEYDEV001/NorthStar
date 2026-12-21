package com.northstar.tenancy.internal;

import com.northstar.tenancy.TenantContext;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** A connection from {@link TenantGuardDataSource}: it refuses statements until a tenant transaction is begun on it. */
interface TenantGuardedConnection extends Connection {

    /**
     * Sets app.tenant_id, app.user_id and app.role for the current transaction on this connection, with bind
     * parameters, and allows statements until the transaction ends. In a webhook context the only statement allowed is
     * {@link com.northstar.tenancy.WebhookRouting#INSERT_WEBHOOK_EVENT}.
     */
    void beginTenantTransaction(TenantContext context) throws SQLException;

    /**
     * Sets only app.user_id for the current transaction and allows exactly one statement, the membership lookup. Used
     * at login, before any tenant is known.
     */
    void beginMembershipLookup(UUID userId) throws SQLException;

    /**
     * Sets only app.user_id for the current transaction and allows exactly one statement, the invite acceptance. Used
     * before the invitee has any tenant context.
     */
    void beginInviteAcceptance(UUID userId) throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the scan for tenants with due actions. Used by the job sweeper,
     * which starts without a tenant; it returns tenant IDs only.
     */
    void beginDueActionScan() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the scan for tenants with webhook events still unprocessed past
     * a grace period (step 2.4a). Used by the webhook sweep, which starts without a tenant; it returns tenant IDs only.
     */
    void beginUnprocessedWebhookScan() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the scan for tenants with engine events waiting past a grace
     * period (step 3.4a). Used by the engine's event sweep, which starts without a tenant; it returns tenant IDs only.
     */
    void beginUnprocessedEventScan() throws SQLException;

    /**
     * Starts a transaction for the timer sweep's scan (step 3.6a): no context at all, and only
     * {@link TenantGuardDataSource#DUE_TIMER_TENANTS} may run.
     */
    void beginDueTimerScan() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the WhatsApp routing lookup (step 2.2). Used for an inbound
     * webhook before its tenant is known; it returns phone number IDs and tenant IDs only.
     */
    void beginWhatsAppRouting() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the WhatsApp routing lookup by WABA ID (step 2.8a). Used for a
     * webhook change that names only its business account; it returns WABA IDs and tenant IDs only.
     */
    void beginWhatsAppWabaRouting() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the scan for tenants with a connected WhatsApp integration and a
     * number (step 2.8a). Used by the scheduled sync, which starts without a tenant; it returns tenant IDs only.
     */
    void beginWhatsAppTenantScan() throws SQLException;

    /**
     * Sets no context and allows exactly one statement, the scan for tenants with Google connect attempts to tidy (step
     * 6.2a). Used by the attempts' sweep, which starts without a tenant; it returns tenant IDs only.
     */
    void beginGoogleConnectSweepScan() throws SQLException;

    /** Sets no context and allows exactly one statement, parking a delivery with a bad signature (P15). */
    void beginInvalidSignatureParking() throws SQLException;

    /** Sets no context and allows exactly one statement, parking a delivery for an unknown account (P16). */
    void beginUnknownAccountParking() throws SQLException;
}
