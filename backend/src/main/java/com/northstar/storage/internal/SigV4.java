package com.northstar.storage.internal;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AWS Signature Version 4 (step 4.5a), the one Supabase Storage's S3 endpoint takes, with the JDK alone: no AWS SDK
 * (decided 20 Dec 2026). Header signing only, as the S3 adapter needs: no query-string signing, no chunked payloads.
 * Checked against AWS's published examples ({@code SigV4Tests}).
 *
 * <p>The canonical request is the method, the URI-encoded path (each segment encoded once, as S3 wants, slashes kept),
 * the query string (empty here), each signed header as {@code name:value} in name order, the signed headers' names, and
 * the payload's SHA-256; the string to sign is the algorithm, the time, the scope and that request's SHA-256; the key is
 * an HMAC-SHA256 chain of the secret, the date, the region, the service and {@code aws4_request}. Nothing is logged.
 */
final class SigV4 {

    static final String ALGORITHM = "AWS4-HMAC-SHA256";

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();

    private final String accessKeyId;
    private final byte[] secret;
    private final String region;
    private final String service;

    SigV4(String accessKeyId, String secretAccessKey, String region, String service) {
        this.accessKeyId = Objects.requireNonNull(accessKeyId, "accessKeyId");
        this.secret =
                ("AWS4" + Objects.requireNonNull(secretAccessKey, "secretAccessKey")).getBytes(StandardCharsets.UTF_8);
        this.region = Objects.requireNonNull(region, "region");
        this.service = Objects.requireNonNull(service, "service");
    }

    /** The {@code x-amz-date} value for this instant. */
    static String amzDate(Instant at) {
        return AMZ_DATE.format(at);
    }

    /** The lowercase hex SHA-256 of the bytes: a payload's hash. */
    static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The {@code Authorization} header's value for this request.
     *
     * @param path the request's path, not yet encoded (e.g. {@code /storage/v1/s3/media/<key>}); it is encoded here
     *     segment by segment, and must be sent encoded the same way
     * @param headers the headers to sign, by name; {@code host} and {@code x-amz-date} must be among them, with the
     *     values sent
     * @param payloadSha256 the payload's {@link #sha256Hex}
     */
    String authorization(String method, String path, Map<String, String> headers, String payloadSha256, Instant at) {
        SortedMap<String, String> signed = new TreeMap<>();
        headers.forEach((name, value) -> signed.put(name.toLowerCase(java.util.Locale.ROOT), canonicalValue(value)));
        if (!signed.containsKey("host") || !amzDate(at).equals(signed.get("x-amz-date"))) {
            throw new IllegalArgumentException("host and x-amz-date are signed, x-amz-date at the signing time");
        }
        String signedHeaders = String.join(";", signed.keySet());
        String canonicalHeaders = signed.entrySet().stream()
                .map(header -> header.getKey() + ":" + header.getValue() + "\n")
                .collect(Collectors.joining());
        String canonicalRequest = method + "\n" + canonicalUri(path) + "\n" + "\n" + canonicalHeaders + "\n"
                + signedHeaders + "\n" + payloadSha256;

        String date = DATE.format(at);
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = ALGORITHM + "\n" + amzDate(at) + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] key = hmac(secret, date);
        key = hmac(key, region);
        key = hmac(key, service);
        key = hmac(key, "aws4_request");
        String signature = HEX.formatHex(hmac(key, stringToSign));
        return ALGORITHM + " Credential=" + accessKeyId + "/" + scope + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;
    }

    /** Each segment URI-encoded once (RFC 3986 unreserved characters kept), the slashes between them kept. */
    static String canonicalUri(String path) {
        if (path == null || path.isEmpty()) return "/";
        StringBuilder out = new StringBuilder();
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            boolean unreserved = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_'
                    || c == '.'
                    || c == '~'
                    || c == '/';
            if (unreserved) {
                out.append(c);
            } else {
                out.append('%').append(HEX.withUpperCase().toHexDigits(b));
            }
        }
        return out.toString();
    }

    /** A header's value as signed: trimmed, runs of spaces made one. */
    private static String canonicalValue(String value) {
        return value.strip().replaceAll(" +", " ");
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Never the key or the secret. */
    @Override
    public String toString() {
        return "SigV4[region=" + region + ", service=" + service + "]";
    }
}
