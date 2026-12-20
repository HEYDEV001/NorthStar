package com.northstar.integrations.internal;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Fetches a client's media from Meta's Graph API (step 4.5a; integration-specs.md section 2, How step 4.5a downloads and
 * stores media; Meta's media page, checked 20 Dec 2026) with the business's token as a bearer token, on Java's own
 * HttpClient with no redirects, on the same base URL and pinned version as the send adapter:
 *
 * <ul>
 *   <li>{@code GET /{version}/{media-id}?phone_number_id=<number>}: Meta answers only if the media came to that number.
 *       A 404, or Meta's code 100 here (an unknown or expired ID), is permanent {@value #MEDIA_EXPIRED}; any other
 *       failure is classified by {@link MetaErrors}. An answer without a URL is retryable {@value #RESPONSE_UNREADABLE}.
 *   <li>{@code GET <url>}: only an {@code https} URL to {@value #DOWNLOAD_HOST} on the default port, with no
 *       credentials, gets the token (Meta's page names no host); anything else is permanent {@value #URL_REFUSED},
 *       unless the configured base URL is a loopback stand-in (tests), whose own origin is then the one allowed. A
 *       {@code Content-Length} over the cap stops at once, and reading stops one byte past it: permanent
 *       {@value #TOO_LARGE}. A 404 is retryable {@value #URL_EXPIRED} (Meta: ask for a new URL, which the next attempt
 *       does); a 401 is auth; 408, 429 and 5xx are retryable; any other status is permanent {@code http_<status>}. An
 *       empty body is retryable {@value #EMPTY}.
 * </ul>
 *
 * <p>Logs carry the HTTP status, Meta's numeric code, the class, our code and Meta's trace ID; never the token, the
 * media or number IDs, the URL, the bytes, or Meta's error message.
 */
final class CloudApiWhatsAppMediaReader implements WhatsAppMediaReader {

    private static final Logger log = LoggerFactory.getLogger(CloudApiWhatsAppMediaReader.class);

    static final String DOWNLOAD_HOST = "lookaside.fbsbx.com";

    static final String MEDIA_EXPIRED = WhatsAppMediaSlices.MEDIA_EXPIRED;
    static final String RESPONSE_UNREADABLE = "response_unreadable";
    static final String URL_REFUSED = "media_url_refused";
    static final String URL_EXPIRED = "media_url_expired";
    static final String TOO_LARGE = "media_too_large";
    static final String EMPTY = "media_empty";

    /** A download gets this long; the details read the send adapter's 15 seconds. */
    static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(60);

    /** Graph's code for an invalid parameter: here, a media ID it does not know, or no longer keeps. */
    private static final int INVALID_PARAMETER = 100;

    private static final Pattern DIGITS = Pattern.compile("\\d{1,64}");

    private final HttpClient http;
    private final URI baseUrl;
    private final String version;
    private final Duration requestTimeout;
    private final boolean loopbackStandIn;

    CloudApiWhatsAppMediaReader(HttpClient http, URI baseUrl, String version, Duration requestTimeout) {
        this.http = Objects.requireNonNull(http, "http");
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.version = Objects.requireNonNull(version, "version");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.loopbackStandIn = "http".equals(baseUrl.getScheme());
    }

    @Override
    public Details details(String mediaId, String phoneNumberId, Secret businessToken) {
        if (mediaId == null
                || !DIGITS.matcher(mediaId).matches()
                || phoneNumberId == null
                || !DIGITS.matcher(phoneNumberId).matches()) {
            return detailsFailed(permanent(WhatsAppInboundMessage.PAYLOAD_INVALID));
        }
        HttpRequest request = HttpRequest.newBuilder(
                        baseUrl.resolve("/" + version + "/" + mediaId + "?phone_number_id=" + phoneNumberId))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + businessToken.utf8())
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            return detailsFailed(retryable("timeout"));
        } catch (IOException e) {
            return detailsFailed(retryable("connection_error"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return detailsFailed(retryable("interrupted"));
        }

        JsonNode json = GraphAnswers.parse(response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            JsonNode error = GraphAnswers.error(json);
            Integer metaCode = GraphAnswers.metaCode(error);
            ActionOutcome.Failed failure =
                    response.statusCode() == 404 || (metaCode != null && metaCode == INVALID_PARAMETER)
                            ? permanent(MEDIA_EXPIRED)
                            : MetaErrors.classify(
                                    response.statusCode(),
                                    metaCode,
                                    GraphAnswers.retryAfter(response).orElse(null));
            log.warn(
                    "whatsapp.cloud_api.media_details_failed status={} meta_code={} class={} code={} fbtrace_id={}",
                    response.statusCode(),
                    metaCode == null ? "none" : metaCode,
                    failure.failureClass().databaseValue(),
                    failure.code(),
                    GraphAnswers.traceId(error));
            return new Failed(failure);
        }
        String url = json == null || !json.isObject() ? null : text(json.get("url"));
        if (url == null) return detailsFailed(retryable(RESPONSE_UNREADABLE));
        return new Described(
                url, text(json.get("mime_type")), text(json.get("sha256")), fileSize(json.get("file_size")));
    }

    @Override
    public Download download(String url, int cap, Secret businessToken) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return downloadFailed(permanent(URL_REFUSED));
        }
        if (!allowed(uri)) return downloadFailed(permanent(URL_REFUSED));
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(DOWNLOAD_TIMEOUT)
                .header("Authorization", "Bearer " + businessToken.utf8())
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                int status = response.statusCode();
                if (status < 200 || status >= 300) return downloadFailed(status(status, response));
                OptionalLong length = response.headers().firstValueAsLong("content-length");
                if (length.isPresent() && length.getAsLong() > cap) return downloadFailed(permanent(TOO_LARGE));
                byte[] bytes = body.readNBytes(cap + 1);
                if (bytes.length > cap) return downloadFailed(permanent(TOO_LARGE));
                if (bytes.length == 0) return downloadFailed(retryable(EMPTY));
                return new Downloaded(bytes);
            }
        } catch (HttpTimeoutException e) {
            return downloadFailed(retryable("timeout"));
        } catch (IOException e) {
            return downloadFailed(retryable("connection_error"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return downloadFailed(retryable("interrupted"));
        }
    }

    /**
     * The token goes only to Meta's download host over HTTPS on the default port, with no credentials in the URL; or,
     * when the base URL is a loopback stand-in (tests), to that stand-in's own origin.
     */
    boolean allowed(URI uri) {
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) return false;
        if (loopbackStandIn) {
            return "http".equals(uri.getScheme())
                    && uri.getHost().equals(baseUrl.getHost())
                    && uri.getPort() == baseUrl.getPort();
        }
        return "https".equals(uri.getScheme())
                && DOWNLOAD_HOST.equals(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private static ActionOutcome.Failed status(int status, HttpResponse<InputStream> response) {
        if (status == 404) return retryable(URL_EXPIRED);
        if (status == 401) return new ActionOutcome.Failed(FailureClass.AUTH, "http_401", null);
        if (status >= 500 || status == 408 || status == 429) {
            String retryAfter = response.headers().firstValue("retry-after").orElse("");
            Duration wait = retryAfter.matches("\\d{1,6}") ? Duration.ofSeconds(Long.parseLong(retryAfter)) : null;
            return new ActionOutcome.Failed(FailureClass.RETRYABLE, "http_" + status, wait);
        }
        return permanent("http_" + status);
    }

    /** Meta sends {@code file_size} as a string of digits; a number is taken too. */
    private static Long fileSize(JsonNode node) {
        if (node == null) return null;
        if (node.isString() && node.stringValue().matches("\\d{1,12}")) return Long.parseLong(node.stringValue());
        if (node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0) return node.longValue();
        return null;
    }

    private static Details detailsFailed(ActionOutcome.Failed failure) {
        log.warn(
                "whatsapp.cloud_api.media_details_failed class={} code={}",
                failure.failureClass().databaseValue(),
                failure.code());
        return new Failed(failure);
    }

    private static Download downloadFailed(ActionOutcome.Failed failure) {
        log.warn(
                "whatsapp.cloud_api.media_download_failed class={} code={}",
                failure.failureClass().databaseValue(),
                failure.code());
        return new Failed(failure);
    }

    private static ActionOutcome.Failed permanent(String code) {
        return new ActionOutcome.Failed(FailureClass.PERMANENT, code, null);
    }

    private static ActionOutcome.Failed retryable(String code) {
        return new ActionOutcome.Failed(FailureClass.RETRYABLE, code, null);
    }

    private static String text(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }
}
