package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The Graph API media adapter (step 4.5a; integration-specs.md section 2, How step 4.5a downloads and stores media),
 * against a loopback stand-in for Meta: the two requests, how each failure is classified, the size cap, where the token
 * may go, and logs that never carry the token, the IDs or the URL.
 */
class CloudApiWhatsAppMediaReaderTests {

    private static final String TOKEN = "EAAG-test-token-not-real";
    private static final String MEDIA_ID = "1037543291543636";
    private static final String NUMBER_ID = "106540352242922";

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final AtomicInteger detailsStatus = new AtomicInteger(200);
    private final AtomicReference<String> detailsBody = new AtomicReference<>();
    private final AtomicInteger fileStatus = new AtomicInteger(200);
    private final AtomicReference<byte[]> fileBody = new AtomicReference<>(new byte[0]);
    private final AtomicReference<String> retryAfter = new AtomicReference<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(CloudApiWhatsAppMediaReader.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    private HttpServer meta;
    private String origin;
    private CloudApiWhatsAppMediaReader reader;

    @BeforeEach
    void start() throws IOException {
        appender.start();
        logger.addAppender(appender);
        meta = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        meta.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            boolean file = exchange.getRequestURI().getPath().startsWith("/file/");
            byte[] body = file
                    ? fileBody.get()
                    : (detailsBody.get() == null ? "" : detailsBody.get()).getBytes(StandardCharsets.UTF_8);
            if (retryAfter.get() != null) exchange.getResponseHeaders().add("Retry-After", retryAfter.get());
            exchange.sendResponseHeaders(
                    file ? fileStatus.get() : detailsStatus.get(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
            exchange.close();
        });
        meta.start();
        origin = "http://127.0.0.1:" + meta.getAddress().getPort();
        reader = new CloudApiWhatsAppMediaReader(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                URI.create(origin),
                "v23.0",
                Duration.ofSeconds(15));
    }

    @AfterEach
    void stop() {
        meta.stop(0);
        logger.detachAppender(appender);
        appender.stop();
    }

    private static Secret token() {
        return Secret.ofUtf8(TOKEN);
    }

    @Test
    void theDetailsAreReadForTheNumberTheMediaCameTo() {
        detailsBody.set("{\"messaging_product\":\"whatsapp\",\"url\":\"" + origin + "/file/abc\","
                + "\"mime_type\":\"audio/ogg; codecs=opus\",\"sha256\":\"" + "a".repeat(64) + "\","
                + "\"file_size\":\"5120\",\"id\":\"" + MEDIA_ID + "\"}");

        WhatsAppMediaReader.Details details = reader.details(MEDIA_ID, NUMBER_ID, token());

        assertThat(details)
                .isEqualTo(new WhatsAppMediaReader.Described(
                        origin + "/file/abc", "audio/ogg; codecs=opus", "a".repeat(64), 5120L));
        assertThat(details.toString()).isEqualTo("Described[fileSize=5120]");
        assertThat(requests).containsExactly("GET /v23.0/" + MEDIA_ID + "?phone_number_id=" + NUMBER_ID);
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
    }

    @Test
    void aNumericFileSizeIsTakenAndAnythingElseIsNoSize() {
        detailsBody.set("{\"url\":\"" + origin + "/file/a\",\"mime_type\":\"image/png\",\"file_size\":42}");
        assertThat(reader.details(MEDIA_ID, NUMBER_ID, token()))
                .isEqualTo(new WhatsAppMediaReader.Described(origin + "/file/a", "image/png", null, 42L));

        detailsBody.set("{\"url\":\"" + origin + "/file/a\",\"file_size\":\"12 MB\"}");
        assertThat(reader.details(MEDIA_ID, NUMBER_ID, token()))
                .isEqualTo(new WhatsAppMediaReader.Described(origin + "/file/a", null, null, null));
    }

    @Test
    void anUnknownOrExpiredMediaIdIsPermanent() {
        detailsStatus.set(404);
        detailsBody.set("{}");
        assertThat(failure(reader.details(MEDIA_ID, NUMBER_ID, token())))
                .isEqualTo(permanent(CloudApiWhatsAppMediaReader.MEDIA_EXPIRED));

        detailsStatus.set(400);
        detailsBody.set("{\"error\":{\"message\":\"Unsupported get request.\",\"code\":100,\"fbtrace_id\":\"Ax1\"}}");
        assertThat(failure(reader.details(MEDIA_ID, NUMBER_ID, token())))
                .isEqualTo(permanent(CloudApiWhatsAppMediaReader.MEDIA_EXPIRED));
        assertNothingSecretLogged();
    }

    @Test
    void otherDetailsFailuresAreClassifiedLikeTheSendAdapters() {
        detailsStatus.set(401);
        detailsBody.set("{\"error\":{\"code\":190,\"message\":\"Error validating access token\"}}");
        assertThat(failure(reader.details(MEDIA_ID, NUMBER_ID, token())).failureClass())
                .isEqualTo(FailureClass.AUTH);

        detailsStatus.set(503);
        detailsBody.set("");
        retryAfter.set("7");
        ActionOutcome.Failed unavailable = failure(reader.details(MEDIA_ID, NUMBER_ID, token()));
        assertThat(unavailable.failureClass()).isEqualTo(FailureClass.RETRYABLE);

        retryAfter.set(null);
        detailsStatus.set(200);
        detailsBody.set("{\"mime_type\":\"image/png\"}");
        assertThat(failure(reader.details(MEDIA_ID, NUMBER_ID, token())))
                .as("an answer without a URL")
                .isEqualTo(retryable(CloudApiWhatsAppMediaReader.RESPONSE_UNREADABLE));

        detailsBody.set("not json");
        assertThat(failure(reader.details(MEDIA_ID, NUMBER_ID, token())))
                .isEqualTo(retryable(CloudApiWhatsAppMediaReader.RESPONSE_UNREADABLE));
        assertNothingSecretLogged();
    }

    @Test
    void idsThatAreNotDigitsAreNeverSent() {
        for (String[] ids : new String[][] {
            {"../me", NUMBER_ID}, {MEDIA_ID, "1?x=2"}, {null, NUMBER_ID}, {MEDIA_ID, null}, {"", NUMBER_ID}
        }) {
            assertThat(failure(reader.details(ids[0], ids[1], token())))
                    .isEqualTo(permanent(WhatsAppInboundMessage.PAYLOAD_INVALID));
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void theFileIsDownloadedWithTheToken() {
        fileBody.set(new byte[] {1, 2, 3});

        WhatsAppMediaReader.Download download = reader.download(origin + "/file/abc?ext=1", 10, token());

        assertThat(download).isInstanceOfSatisfying(WhatsAppMediaReader.Downloaded.class, downloaded -> {
            assertThat(downloaded.bytes()).containsExactly(1, 2, 3);
            assertThat(downloaded.toString()).isEqualTo("Downloaded[bytes=3]");
        });
        assertThat(requests).containsExactly("GET /file/abc?ext=1");
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
    }

    @Test
    void aFileOverTheCapIsPermanentAndOneAtTheCapIsKept() {
        fileBody.set(new byte[11]);
        assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                .isEqualTo(permanent(CloudApiWhatsAppMediaReader.TOO_LARGE));

        fileBody.set(new byte[10]);
        assertThat(reader.download(origin + "/file/a", 10, token()))
                .isInstanceOfSatisfying(
                        WhatsAppMediaReader.Downloaded.class,
                        d -> assertThat(d.bytes()).hasSize(10));
    }

    @Test
    void downloadFailuresAreClassified() {
        fileStatus.set(404);
        assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                .as("Meta: ask for a new URL, which the next attempt does")
                .isEqualTo(retryable(CloudApiWhatsAppMediaReader.URL_EXPIRED));

        fileStatus.set(401);
        assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                .isEqualTo(new ActionOutcome.Failed(FailureClass.AUTH, "http_401", null));

        fileStatus.set(429);
        retryAfter.set("30");
        assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                .isEqualTo(new ActionOutcome.Failed(FailureClass.RETRYABLE, "http_429", Duration.ofSeconds(30)));
        retryAfter.set(null);

        for (int status : new int[] {500, 502, 408}) {
            fileStatus.set(status);
            assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                    .isEqualTo(new ActionOutcome.Failed(FailureClass.RETRYABLE, "http_" + status, null));
        }
        for (int status : new int[] {400, 403, 410}) {
            fileStatus.set(status);
            assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                    .isEqualTo(permanent("http_" + status));
        }

        fileStatus.set(200);
        fileBody.set(new byte[0]);
        assertThat(failure(reader.download(origin + "/file/a", 10, token())))
                .isEqualTo(retryable(CloudApiWhatsAppMediaReader.EMPTY));

        meta.stop(0);
        assertThat(failure(reader.download(origin + "/file/a", 10, token()))).isEqualTo(retryable("connection_error"));
        assertNothingSecretLogged();
    }

    @Test
    void theTokenGoesToNoOtherOriginThanTheStandIns() {
        for (String url : new String[] {
            "http://127.0.0.1:1/file/a",
            "http://localhost:" + meta.getAddress().getPort() + "/file/a",
            "https://127.0.0.1:" + meta.getAddress().getPort() + "/file/a",
            "http://user:pass@127.0.0.1:" + meta.getAddress().getPort() + "/file/a",
            "https://lookaside.fbsbx.com/file/a",
            "not a url at all",
            "/file/a"
        }) {
            assertThat(failure(reader.download(url, 10, token())))
                    .as(url)
                    .isEqualTo(permanent(CloudApiWhatsAppMediaReader.URL_REFUSED));
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void inProductionOnlyMetasDownloadHostOverHttpsGetsTheToken() {
        CloudApiWhatsAppMediaReader production = new CloudApiWhatsAppMediaReader(
                HttpClient.newHttpClient(), URI.create("https://graph.facebook.com"), "v23.0", Duration.ofSeconds(15));

        assertThat(production.allowed(URI.create("https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=1")))
                .isTrue();
        assertThat(production.allowed(URI.create("https://lookaside.fbsbx.com:443/x")))
                .isTrue();
        for (String url : new String[] {
            "http://lookaside.fbsbx.com/x",
            "https://lookaside.fbsbx.com:8443/x",
            "https://lookaside.fbsbx.com.evil.example/x",
            "https://evil.example/lookaside.fbsbx.com",
            "https://user@lookaside.fbsbx.com/x",
            "https://lookaside.fbsbx.com/x#frag",
            "https://graph.facebook.com/x",
            "http://127.0.0.1/x"
        }) {
            assertThat(production.allowed(URI.create(url))).as(url).isFalse();
        }
    }

    private static ActionOutcome.Failed failure(Object answer) {
        assertThat(answer).isInstanceOf(WhatsAppMediaReader.Failed.class);
        return ((WhatsAppMediaReader.Failed) answer).failure();
    }

    private static ActionOutcome.Failed permanent(String code) {
        return new ActionOutcome.Failed(FailureClass.PERMANENT, code, null);
    }

    private static ActionOutcome.Failed retryable(String code) {
        return new ActionOutcome.Failed(FailureClass.RETRYABLE, code, null);
    }

    private void assertNothingSecretLogged() {
        assertThat(appender.list).isNotEmpty();
        assertThat(appender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(line -> assertThat(line)
                        .doesNotContain(
                                TOKEN, MEDIA_ID, NUMBER_ID, "/file/", "127.0.0.1", "validating", "Unsupported"));
    }
}
