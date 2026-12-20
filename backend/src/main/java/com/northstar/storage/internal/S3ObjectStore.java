package com.northstar.storage.internal;

import com.northstar.storage.MediaStore;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Supabase Storage through its S3 endpoint (step 4.5a; integration-specs.md section 2, Media storage): path-style
 * {@code PUT} and {@code GET <endpoint>/<bucket>/<key>}, signed with {@link SigV4} over the payload's SHA-256, on the
 * JDK's own HTTP client, HTTP/1.1, no redirects, {@value #TIMEOUT_SECONDS} seconds a request.
 *
 * <p>A timeout, a lost connection, 408, 429 and 5xx are retryable; a 401 or 403 is permanent {@value #REJECTED} with an
 * ERROR {@code media_store.key_rejected} (the platform's keys, as a rejected Resend key is); a 404 on a read is permanent
 * {@value ObjectStore#NOT_FOUND}; any other status is permanent {@code media_store_http_<status>}. A read stops one byte
 * past {@value #MAX_BYTES} bytes ({@code media_too_large}). Logs carry the method, the status and the code: never the
 * key, the keys, the signature or the bytes.
 */
final class S3ObjectStore implements ObjectStore {

    private static final Logger log = LoggerFactory.getLogger(S3ObjectStore.class);

    static final long TIMEOUT_SECONDS = 60;
    static final int MAX_BYTES = 16 * 1024 * 1024;

    static final String REJECTED = "media_store_rejected";
    static final String TIMEOUT = "media_store_timeout";
    static final String CONNECTION_ERROR = "media_store_connection_error";
    static final String TOO_LARGE = "media_too_large";

    private final HttpClient http;
    private final URI endpoint;
    private final String bucket;
    private final SigV4 signer;
    private final Clock clock;

    S3ObjectStore(HttpClient http, URI endpoint, String bucket, SigV4 signer, Clock clock) {
        this.http = Objects.requireNonNull(http, "http");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public MediaStore.Put put(String key, byte[] bytes, String contentType) {
        String payloadHash = SigV4.sha256Hex(bytes);
        HttpRequest request = signed("PUT", key, payloadHash, contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (ok(response.statusCode())) return new MediaStore.Stored(key);
            return failed("PUT", response.statusCode());
        } catch (HttpTimeoutException e) {
            return transport("PUT", TIMEOUT);
        } catch (IOException e) {
            return transport("PUT", CONNECTION_ERROR);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return transport("PUT", "interrupted");
        }
    }

    @Override
    public MediaStore.Read get(String key) {
        HttpRequest request =
                signed("GET", key, SigV4.sha256Hex(new byte[0]), null).GET().build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (!ok(response.statusCode())) {
                    return response.statusCode() == 404
                            ? new MediaStore.Failed(false, NOT_FOUND)
                            : failed("GET", response.statusCode());
                }
                byte[] bytes = body.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) return transport("GET", TOO_LARGE, false);
                String type = response.headers().firstValue("content-type").orElse(null);
                return new MediaStore.Found(bytes, type);
            }
        } catch (HttpTimeoutException e) {
            return transport("GET", TIMEOUT);
        } catch (IOException e) {
            return transport("GET", CONNECTION_ERROR);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return transport("GET", "interrupted");
        }
    }

    /** The request with its signed headers; contentType only on a put. */
    private HttpRequest.Builder signed(String method, String key, String payloadHash, String contentType) {
        String path = basePath() + "/" + bucket + "/" + key;
        URI uri = endpoint.resolve(SigV4.canonicalUri(path));
        Instant at = clock.instant();
        String amzDate = SigV4.amzDate(at);
        Map<String, String> headers = new java.util.TreeMap<>();
        headers.put("host", host(uri));
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", amzDate);
        if (contentType != null) headers.put("content-type", contentType);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("x-amz-content-sha256", payloadHash)
                .header("x-amz-date", amzDate)
                .header("Authorization", signer.authorization(method, path, headers, payloadHash, at));
        if (contentType != null) builder.header("Content-Type", contentType);
        return builder;
    }

    /** The endpoint's path without a trailing slash ({@code /storage/v1/s3}), or empty. */
    private String basePath() {
        String path = endpoint.getRawPath() == null ? "" : endpoint.getRawPath();
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /** The Host header as the JDK's client sends it: the host, and the port unless it is the scheme's default. */
    static String host(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port == -1 || ("https".equals(uri.getScheme()) ? port == 443 : port == 80);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    private static boolean ok(int status) {
        return status >= 200 && status < 300;
    }

    private static MediaStore.Failed failed(String method, int status) {
        if (status == 401 || status == 403) {
            log.error("media_store.key_rejected method={} status={} code={}", method, status, REJECTED);
            return new MediaStore.Failed(false, REJECTED);
        }
        boolean retryable = status >= 500 || status == 408 || status == 429;
        MediaStore.Failed failure = new MediaStore.Failed(retryable, "media_store_http_" + status);
        log.warn(
                "media_store.failed method={} status={} retryable={} code={}",
                method,
                status,
                retryable,
                failure.code());
        return failure;
    }

    private static MediaStore.Failed transport(String method, String code) {
        return transport(method, code, true);
    }

    private static MediaStore.Failed transport(String method, String code, boolean retryable) {
        log.warn("media_store.failed method={} retryable={} code={}", method, retryable, code);
        return new MediaStore.Failed(retryable, code);
    }

    @Override
    public String toString() {
        return "S3ObjectStore[bucket=" + bucket + "]";
    }
}
