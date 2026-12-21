package com.northstar.scheduling.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The hash stored with a request's Idempotency-Key (P21): SHA-256, in lowercase hex, of the operation and the request's
 * fields, each length-prefixed so no two requests share an encoding, as the other modules' writes do. Never logged.
 */
final class RequestHashes {

    private RequestHashes() {}

    static String of(String operation, String... fields) {
        StringBuilder canonical = new StringBuilder(operation).append(":v1");
        for (String field : fields) {
            canonical.append('|').append(field.length()).append(':').append(field);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is always available", impossible);
        }
    }
}
