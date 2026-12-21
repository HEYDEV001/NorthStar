package com.northstar.integrations.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The random values of a Google connect (step 6.2a, integration-specs.md section 4): the one-time state and the PKCE
 * verifier, each 32 bytes from {@link SecureRandom} as base64url without padding (43 characters), the state's SHA-256
 * as stored, and the verifier's S256 challenge (RFC 7636). Nothing here logs.
 */
final class OAuthValues {

    /** A state or a verifier as made here: 43 base64url characters. */
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private OAuthValues() {}

    /** 32 random bytes as base64url without padding. */
    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64URL.encodeToString(bytes);
    }

    /** The lowercase hex SHA-256 of the value's ASCII bytes: how a state is stored. */
    static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256(value));
    }

    /** The S256 code challenge of a verifier: base64url(SHA-256(ASCII(verifier))), without padding. */
    static String challenge(String verifier) {
        return BASE64URL.encodeToString(sha256(verifier));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
