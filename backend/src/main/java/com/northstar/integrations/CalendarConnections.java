package com.northstar.integrations;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The Google calendar connections (step 6.2a; data-model.md section 8, {@code calendar_connections}) as the connect
 * flow in this module needs them. The table is scheduling's, so this is a port scheduling implements: integrations
 * never reads or writes it directly. A member's connection is named by their membership ID, the business's by null.
 *
 * <p>Every method runs in the caller's tenant scope and joins the caller's transaction, which it requires. Staff see
 * only their own connection (the table's RLS), never a colleague's or the business's.
 */
public interface CalendarConnections {

    /** A connection as the connect flow reports it: never its credential. */
    record Connection(
            UUID id,
            UUID membershipId,
            String status,
            Instant lastSyncedAt,
            String lastErrorCode,
            Instant lastErrorAt) {}

    /** The connection of this member, or of the business when null, if there is one. */
    Optional<Connection> find(UUID membershipId);

    /**
     * Creates the connection of this member, or of the business when null, as connected on this credential, and returns
     * its ID; empty, changing nothing, when that calendar already has a connection. Only the system actor (the worker's
     * connect action) creates one.
     */
    Optional<UUID> connect(UUID membershipId, UUID credentialId);
}
