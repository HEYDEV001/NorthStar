package com.northstar.tenancy;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What background jobs need to know about tenants before they have, or to choose, a tenant scope (step 1.10), and who
 * the current member is.
 */
public interface TenantDirectory {

    /** Whether the current scope's tenant exists. Requires a tenant scope; RLS shows only that tenant's own row. */
    boolean currentTenantExists();

    /** The current member's active membership in the scope's tenant; empty for the system and webhook actors. */
    Optional<UUID> currentMembershipId();

    /**
     * Whether this is an active membership of the scope's tenant, holding it with a shared row lock until the caller's
     * transaction ends, so it cannot be deactivated before what the caller assigns to it commits (step 2.10: an admin
     * assigning a manual lead). False for a missing, invited or deactivated membership and another tenant's, alike.
     * Runs only inside the caller's transaction, as an admin.
     */
    boolean lockActiveMembership(UUID membershipId);

    /**
     * {@link #lockActiveMembership}, returning the membership's role (admin or staff) when it is active (step 3.9b: an
     * admin giving a task to a member). Empty for a missing, invited or deactivated membership and another tenant's,
     * alike. Runs only inside the caller's transaction, as an admin.
     */
    Optional<Role> lockActiveMemberRole(UUID membershipId);

    /**
     * The role (admin or staff) of an active membership of the scope's tenant, read without a lock (step 6.2a: the
     * Google connect worker checking that the member who connects is still active, and still an admin for the business's
     * calendar). Empty for a missing, invited or deactivated membership and another tenant's, alike. Any actor in a
     * tenant scope; it joins the caller's transaction or runs in its own.
     */
    Optional<Role> activeMemberRole(UUID membershipId);

    /**
     * Tenants with actions due to run: pending and past their next attempt, or processing with an expired lease. Runs
     * without a tenant scope through the allowlisted northstar.tenants_with_due_actions(), which returns IDs only.
     */
    List<UUID> tenantsWithDueActions();

    /**
     * Tenants with webhook events still unprocessed more than {@code olderThan} after they were received, measured on
     * the database's clock (step 2.4a). Runs without a tenant scope through the allowlisted
     * northstar.tenants_with_unprocessed_webhooks(), which returns IDs only.
     */
    List<UUID> tenantsWithUnprocessedWebhooks(Duration olderThan);

    /**
     * Tenants where a lead's oldest unprocessed engine event (the lead-less events count as one queue) was stored more
     * than {@code olderThan} ago and never attempted, or waits for a retry due more than {@code olderThan} ago, on the
     * database's clock (step 3.4a). Runs without a tenant scope through the allowlisted
     * northstar.tenants_with_unprocessed_events(), which returns IDs only.
     */
    List<UUID> tenantsWithUnprocessedEvents(Duration olderThan);

    /**
     * Tenants with a timer still scheduled more than {@code olderThan} after its fire time, on the database's clock
     * (step 3.6a): its job seems lost. Runs without a tenant scope through the allowlisted
     * northstar.tenants_with_due_timers(), which returns IDs only.
     */
    List<UUID> tenantsWithDueTimers(Duration olderThan);

    /**
     * Tenants whose WhatsApp integration is connected with a credential and who have at least one WhatsApp number: the
     * ones the scheduled WhatsApp sync syncs (step 2.8a). Runs without a tenant scope through the allowlisted
     * northstar.tenants_with_whatsapp(), which returns IDs only.
     */
    List<UUID> tenantsWithWhatsApp();

    /**
     * Tenants with Google connect attempts for the attempts' sweep to tidy (step 6.2a): a state or a code past its 10
     * minutes, an exchange running for more than 15 minutes, or an attempt more than 30 days old, on the database's
     * clock. Runs without a tenant scope through the allowlisted
     * northstar.tenants_with_google_connect_attempts_to_sweep(), which returns IDs only.
     */
    List<UUID> tenantsWithGoogleConnectAttemptsToSweep();
}
