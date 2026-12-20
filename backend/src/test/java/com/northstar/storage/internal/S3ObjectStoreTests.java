package com.northstar.storage.internal;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.northstar.storage.MediaStore;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The S3 adapter of the media store (step 4.5a; integration-specs.md section 2, Media storage), against a loopback
 * stand-in for Supabase Storage's S3 endpoint: the path-style request, the signature the stand-in recomputes, the status
 * mapping, the read cap, and logs that never name the key or the keys.
 */
class S3ObjectStoreTests {

    private static final String KEY_ID = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final Instant NOW = Instant.parse("2026-12-20T10:15:30Z");
    private static final String KEY =
            "0b8f8a3e-35d2-4d0c-9a54-0d7b44c0b3a1/media/7c9e6679-7425-40de-944b-e07fc1f90ae7.jpg";

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<byte[]> responseBody = new AtomicReference<>(new byte[0]);
    private final AtomicReference<String> responseType = new AtomicReference<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(S3ObjectStore.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    private HttpServer storage;
    private S3ObjectStore store;

    record Received(String method, String path, Map<String, String> headers, byte[] body) {}

    @BeforeEach
    void start() throws IOException {
        appender.start();
        logger.addAppender(appender);
        storage = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        storage.createContext("/", exchange -> {
            Map<String, String> headers = new TreeMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(), values.getFirst()));
            received.add(new Received(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    headers,
                    exchange.getRequestBody().readAllBytes()));
            byte[] body = responseBody.get();
            if (responseType.get() != null) exchange.getResponseHeaders().add("Content-Type", responseType.get());
            exchange.sendResponseHeaders(status.get(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
            exchange.close();
        });
        storage.start();
        store = store(URI.create("http://127.0.0.1:" + storage.getAddress().getPort() + "/storage/v1/s3"));
    }

    @AfterEach
    void stop() {
        storage.stop(0);
        logger.detachAppender(appender);
        appender.stop();
    }

    private static S3ObjectStore store(URI endpoint) {
        return new S3ObjectStore(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                endpoint,
                "media",
                new SigV4(KEY_ID, SECRET, "local", "s3"),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void aPutIsAPathStyleSignedRequestWithTheBytesAndTheirType() {
        byte[] bytes = "a picture".getBytes(StandardCharsets.UTF_8);

        MediaStore.Put put = store.put(KEY, bytes, "image/jpeg");

        assertThat(put).isEqualTo(new MediaStore.Stored(KEY));
        Received request = received.getFirst();
        assertThat(request.method()).isEqualTo("PUT");
        assertThat(request.path()).isEqualTo("/storage/v1/s3/media/" + KEY);
        assertThat(request.body()).isEqualTo(bytes);
        assertThat(request.headers())
                .containsEntry("content-type", "image/jpeg")
                .containsEntry("x-amz-date", "20261220T101530Z")
                .containsEntry("x-amz-content-sha256", SigV4.sha256Hex(bytes));
        assertThat(request.headers().get("authorization"))
                .startsWith("AWS4-HMAC-SHA256 Credential=" + KEY_ID + "/20261220/local/s3/aws4_request,"
                        + " SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date,")
                .isEqualTo(expectedSignature(request, SigV4.sha256Hex(bytes)));
    }

    @Test
    void aGetIsSignedOverTheEmptyPayloadAndReturnsTheBytesAndType() {
        byte[] bytes = "a voice note".getBytes(StandardCharsets.UTF_8);
        responseBody.set(bytes);
        responseType.set("audio/ogg");

        MediaStore.Read read = store.get(KEY);

        assertThat(read).isInstanceOfSatisfying(MediaStore.Found.class, found -> {
            assertThat(found.bytes()).isEqualTo(bytes);
            assertThat(found.contentType()).isEqualTo("audio/ogg");
        });
        Received request = received.getFirst();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/storage/v1/s3/media/" + KEY);
        assertThat(request.headers()).doesNotContainKey("content-type");
        String emptyHash = SigV4.sha256Hex(new byte[0]);
        assertThat(request.headers().get("x-amz-content-sha256")).isEqualTo(emptyHash);
        assertThat(request.headers().get("authorization"))
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date,")
                .isEqualTo(expectedSignature(request, emptyHash));
    }

    @Test
    void anEndpointWithATrailingSlashOrNoPathBuildsTheSamePathStyleKey() {
        int port = storage.getAddress().getPort();
        store(URI.create("http://127.0.0.1:" + port + "/storage/v1/s3/")).put(KEY, new byte[] {1}, "image/png");
        store(URI.create("http://127.0.0.1:" + port)).put(KEY, new byte[] {1}, "image/png");

        assertThat(received).extracting(Received::path).containsExactly("/storage/v1/s3/media/" + KEY, "/media/" + KEY);
        for (Received request : received) {
            assertThat(request.headers().get("authorization"))
                    .isEqualTo(expectedSignature(request, SigV4.sha256Hex(new byte[] {1})));
        }
    }

    @Test
    void aRejectedKeyIsPermanentAndLoggedAsAnErrorWithoutTheKeyOrPath() {
        for (int code : new int[] {401, 403}) {
            status.set(code);
            assertThat(store.put(KEY, new byte[] {1}, "image/png"))
                    .isEqualTo(new MediaStore.Failed(false, S3ObjectStore.REJECTED));
            assertThat(store.get(KEY)).isEqualTo(new MediaStore.Failed(false, S3ObjectStore.REJECTED));
        }

        assertThat(appender.list).hasSize(4).allSatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).startsWith("media_store.key_rejected ");
        });
        assertNoSecretsLogged();
    }

    @Test
    void aMissingObjectIsPermanentlyNotFoundOnARead() {
        status.set(404);

        assertThat(store.get(KEY)).isEqualTo(new MediaStore.Failed(false, ObjectStore.NOT_FOUND));
        assertThat(store.put(KEY, new byte[] {1}, "image/png"))
                .as("a 404 on a put is not a missing object (a missing bucket)")
                .isEqualTo(new MediaStore.Failed(false, "media_store_http_404"));
    }

    @Test
    void serverErrorsTimeoutsAndRateLimitsAreRetryableAndOtherStatusesPermanent() {
        Map<Integer, Boolean> retryable = Map.of(
                500, true, 502, true, 503, true, 408, true, 429, true, 400, false, 409, false, 413, false, 415, false);
        retryable.forEach((code, expected) -> {
            status.set(code);
            assertThat(store.put(KEY, new byte[] {1}, "image/png"))
                    .as("PUT %s", code)
                    .isEqualTo(new MediaStore.Failed(expected, "media_store_http_" + code));
            assertThat(store.get(KEY))
                    .as("GET %s", code)
                    .isEqualTo(new MediaStore.Failed(expected, "media_store_http_" + code));
        });
        assertNoSecretsLogged();
    }

    @Test
    void aLostConnectionIsRetryable() {
        storage.stop(0);

        assertThat(store.put(KEY, new byte[] {1}, "image/png"))
                .isEqualTo(new MediaStore.Failed(true, S3ObjectStore.CONNECTION_ERROR));
        assertThat(store.get(KEY)).isEqualTo(new MediaStore.Failed(true, S3ObjectStore.CONNECTION_ERROR));
        assertNoSecretsLogged();
    }

    @Test
    void aReadStopsPastTheCap() {
        responseBody.set(new byte[S3ObjectStore.MAX_BYTES + 1]);

        assertThat(store.get(KEY)).isEqualTo(new MediaStore.Failed(false, S3ObjectStore.TOO_LARGE));
    }

    @Test
    void aReadOfExactlyTheCapIsKept() {
        responseBody.set(new byte[S3ObjectStore.MAX_BYTES]);

        assertThat(store.get(KEY))
                .isInstanceOfSatisfying(
                        MediaStore.Found.class,
                        found -> assertThat(found.bytes()).hasSize(S3ObjectStore.MAX_BYTES));
    }

    @Test
    void theHostHeaderLeavesOutTheSchemesDefaultPort() {
        assertThat(S3ObjectStore.host(URI.create("https://abc.supabase.co/storage/v1/s3")))
                .isEqualTo("abc.supabase.co");
        assertThat(S3ObjectStore.host(URI.create("https://abc.supabase.co:443/x")))
                .isEqualTo("abc.supabase.co");
        assertThat(S3ObjectStore.host(URI.create("https://abc.supabase.co:8443/x")))
                .isEqualTo("abc.supabase.co:8443");
        assertThat(S3ObjectStore.host(URI.create("http://127.0.0.1:54321/x"))).isEqualTo("127.0.0.1:54321");
        assertThat(S3ObjectStore.host(URI.create("http://127.0.0.1/x"))).isEqualTo("127.0.0.1");
    }

    @Test
    void itsToStringNamesTheBucketOnly() {
        assertThat(store.toString()).isEqualTo("S3ObjectStore[bucket=media]").doesNotContain(KEY_ID, SECRET);
    }

    /** The Authorization header the stand-in expects, recomputed from what it received. */
    private static String expectedSignature(Received request, String payloadHash) {
        Map<String, String> signed = new TreeMap<>();
        for (String name : new String[] {"host", "x-amz-content-sha256", "x-amz-date", "content-type"}) {
            String value = request.headers().get(name);
            if (value != null) signed.put(name, value);
        }
        return new SigV4(KEY_ID, SECRET, "local", "s3")
                .authorization(request.method(), request.path(), signed, payloadHash, NOW);
    }

    private void assertNoSecretsLogged() {
        assertThat(appender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(line -> assertThat(line)
                        .doesNotContain(KEY, "media/", "0b8f8a3e", "7c9e6679", KEY_ID, SECRET, "AWS4", "Signature"));
    }
}
