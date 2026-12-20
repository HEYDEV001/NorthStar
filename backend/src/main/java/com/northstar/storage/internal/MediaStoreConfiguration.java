package com.northstar.storage.internal;

import com.northstar.storage.MediaStore;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses the media store's adapter (step 4.5a; integration-specs.md section 2, Media storage, and section 7) by
 * {@code NORTHSTAR_MEDIA_STORE}: {@code none}, the default (blank included), or {@code supabase}, Supabase Storage's S3
 * endpoint. Only the worker stores or reads files, so only a process with the worker on builds the S3 adapter, and there
 * every setting is required; a process with the worker off (an API container) uses {@code none} and never reads the
 * keys. Any other value stops every process. Every message names the setting, never its value. The check reads
 * configuration only: no call to Storage at startup.
 */
@Configuration(proxyBeanMethods = false)
class MediaStoreConfiguration {

    /** The private bucket of inbound media (data-model.md section 12, Storage; db/bootstrap/storage.sql). */
    static final String BUCKET = "media";

    private static final Pattern REGION = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    private static final Pattern ACCESS_KEY_ID = Pattern.compile("[A-Za-z0-9]{16,128}");
    private static final Pattern SECRET = Pattern.compile("[\\x21-\\x7e]{32,128}");
    /** Plain path segments: no percent-encoding, and no {@code .} or {@code ..} segment to climb with. */
    private static final Pattern ENDPOINT_PATH = Pattern.compile("(/(?!\\.{1,2}(?:/|$))[A-Za-z0-9._~-]+)*/?");

    @Bean
    ObjectStore objectStore(
            @Value("${northstar.media-store.provider}") String provider,
            @Value("${northstar.media-store.endpoint}") String endpoint,
            @Value("${northstar.media-store.region}") String region,
            @Value("${northstar.media-store.access-key-id}") String accessKeyId,
            @Value("${northstar.media-store.secret-access-key}") String secretAccessKey,
            @Value("${northstar.worker.enabled}") boolean workerEnabled) {
        return switch (provider) {
            case "none", "" -> new NoObjectStore();
            case "supabase" -> {
                if (!workerEnabled) yield new NoObjectStore();
                yield new S3ObjectStore(
                        HttpClient.newBuilder()
                                .connectTimeout(Duration.ofSeconds(5))
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .build(),
                        endpoint(endpoint),
                        BUCKET,
                        new SigV4(accessKeyId(accessKeyId), secret(secretAccessKey), region(region), "s3"),
                        Clock.systemUTC());
            }
            default -> throw new IllegalStateException("NORTHSTAR_MEDIA_STORE must be none or supabase");
        };
    }

    @Bean
    MediaStore mediaStore(ObjectStore objects) {
        return new TenantMediaStore(objects);
    }

    static URI endpoint(String value) {
        String problem = "NORTHSTAR_MEDIA_STORE_ENDPOINT is required when the worker stores media, as https://host/path"
                + " with no query or credentials";
        if (value == null || value.isBlank()) throw new IllegalStateException(problem);
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(problem);
        }
        boolean bare = uri.getHost() != null
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null
                && ENDPOINT_PATH
                        .matcher(uri.getRawPath() == null ? "" : uri.getRawPath())
                        .matches();
        boolean scheme = "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && loopback(uri.getHost()));
        if (!bare || !scheme) throw new IllegalStateException(problem);
        return uri;
    }

    static String region(String value) {
        if (value == null || !REGION.matcher(value).matches()) {
            throw new IllegalStateException(
                    "NORTHSTAR_MEDIA_STORE_REGION is required when the worker stores media, e.g. ap-south-1");
        }
        return value;
    }

    static String accessKeyId(String value) {
        if (value == null || !ACCESS_KEY_ID.matcher(value).matches()) {
            throw new IllegalStateException(
                    "NORTHSTAR_MEDIA_STORE_ACCESS_KEY_ID is required when the worker stores media: 16 to 128 letters"
                            + " and digits");
        }
        return value;
    }

    static String secret(String value) {
        if (value == null || !SECRET.matcher(value).matches()) {
            throw new IllegalStateException(
                    "NORTHSTAR_MEDIA_STORE_SECRET_ACCESS_KEY is required when the worker stores media: 32 to 128"
                            + " printable characters");
        }
        return value;
    }

    /** A literal loopback address (local Supabase): names are not resolved, so no lookup can make a host local. */
    private static boolean loopback(String host) {
        if (!host.matches("[0-9.]+|\\[[0-9a-fA-F:]+]")) return false;
        try {
            return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
