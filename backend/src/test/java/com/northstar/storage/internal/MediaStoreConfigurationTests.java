package com.northstar.storage.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Choosing the media store's adapter (step 4.5a; integration-specs.md section 2, Media storage): {@code none} by default,
 * the S3 adapter only where the worker runs, every setting checked there, and messages that name the setting, never
 * its value.
 */
class MediaStoreConfigurationTests {

    private static final String ENDPOINT = "https://abcdefghijklmnop.supabase.co/storage/v1/s3";
    private static final String KEY_ID = "0123456789abcdef0123456789abcdef";
    private static final String SECRET = "s3cr3t-0123456789abcdef0123456789abcdef0123456789abcdef";

    private final MediaStoreConfiguration configuration = new MediaStoreConfiguration();

    @Test
    void noneOrBlankNeedsNoSettings() {
        assertThat(configuration.objectStore("none", "", "", "", "", true)).isInstanceOf(NoObjectStore.class);
        assertThat(configuration.objectStore("", "", "", "", "", true)).isInstanceOf(NoObjectStore.class);
    }

    @Test
    void supabaseWithTheWorkerOffNeverReadsTheKeys() {
        assertThat(configuration.objectStore("supabase", "", "", "", "", false)).isInstanceOf(NoObjectStore.class);
    }

    @Test
    void supabaseWithTheWorkerOnBuildsTheS3Adapter() {
        assertThat(configuration.objectStore("supabase", ENDPOINT, "ap-south-1", KEY_ID, SECRET, true))
                .isInstanceOf(S3ObjectStore.class)
                .hasToString("S3ObjectStore[bucket=media]");
        assertThat(configuration.objectStore(
                        "supabase", "http://127.0.0.1:54321/storage/v1/s3", "local", KEY_ID, SECRET, true))
                .as("local Supabase on a loopback literal")
                .isInstanceOf(S3ObjectStore.class);
    }

    @Test
    void anyOtherProviderStopsEveryProcess() {
        for (boolean worker : new boolean[] {true, false}) {
            assertThatThrownBy(() -> configuration.objectStore("s3", ENDPOINT, "ap-south-1", KEY_ID, SECRET, worker))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("NORTHSTAR_MEDIA_STORE must be none or supabase");
        }
    }

    @Test
    void eachMissingSettingIsNamedWhereTheWorkerStoresMedia() {
        assertThatThrownBy(() -> configuration.objectStore("supabase", "", "ap-south-1", KEY_ID, SECRET, true))
                .hasMessageStartingWith("NORTHSTAR_MEDIA_STORE_ENDPOINT is required");
        assertThatThrownBy(() -> configuration.objectStore("supabase", ENDPOINT, "", KEY_ID, SECRET, true))
                .hasMessageStartingWith("NORTHSTAR_MEDIA_STORE_REGION is required");
        assertThatThrownBy(() -> configuration.objectStore("supabase", ENDPOINT, "ap-south-1", "", SECRET, true))
                .hasMessageStartingWith("NORTHSTAR_MEDIA_STORE_ACCESS_KEY_ID is required");
        assertThatThrownBy(() -> configuration.objectStore("supabase", ENDPOINT, "ap-south-1", KEY_ID, "", true))
                .hasMessageStartingWith("NORTHSTAR_MEDIA_STORE_SECRET_ACCESS_KEY is required");
    }

    @Test
    void anEndpointIsHttpsOrALoopbackLiteralWithNothingButAPath() {
        for (String endpoint : new String[] {
            "http://abcdefghijklmnop.supabase.co/storage/v1/s3",
            "http://localhost:54321/storage/v1/s3",
            "http://10.0.0.5:54321/storage/v1/s3",
            "ftp://abcdefghijklmnop.supabase.co/storage/v1/s3",
            "https://user:pass@abcdefghijklmnop.supabase.co/storage/v1/s3",
            "https://abcdefghijklmnop.supabase.co/storage/v1/s3?x=1",
            "https://abcdefghijklmnop.supabase.co/storage/v1/s3#top",
            "https://abcdefghijklmnop.supabase.co/storage/v1/s3/../../x",
            "https://abcdefghijklmnop.supabase.co/storage/./s3",
            "https://abcdefghijklmnop.supabase.co/storage/v1/..",
            "https://abcdefghijklmnop.supabase.co/storage/v1/%2e%2e",
            "abcdefghijklmnop.supabase.co/storage/v1/s3",
            "https:///storage/v1/s3",
            "not a url"
        }) {
            assertThatThrownBy(() -> MediaStoreConfiguration.endpoint(endpoint))
                    .as(endpoint)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("NORTHSTAR_MEDIA_STORE_ENDPOINT is required");
        }
        assertThat(MediaStoreConfiguration.endpoint(ENDPOINT)).hasToString(ENDPOINT);
        assertThat(MediaStoreConfiguration.endpoint("https://abcdefghijklmnop.supabase.co/storage/v1.../s3"))
                .as("dots inside a segment are a name, not a climb")
                .hasToString("https://abcdefghijklmnop.supabase.co/storage/v1.../s3");
        assertThat(MediaStoreConfiguration.endpoint("https://abcdefghijklmnop.supabase.co"))
                .hasToString("https://abcdefghijklmnop.supabase.co");
        assertThat(MediaStoreConfiguration.endpoint("http://[::1]:54321/storage/v1/s3"))
                .hasToString("http://[::1]:54321/storage/v1/s3");
    }

    @Test
    void malformedKeysAndRegionsAreRefusedWithoutEchoingThem() {
        String[][] cases = {
            {"region", "AP-SOUTH-1"},
            {"region", "ap south 1"},
            {"key", "short"},
            {"key", "0123456789abcdef-with-dashes"},
            {"secret", "too-short-secret"},
            {"secret", "a secret with spaces in it and long enough to pass"},
        };
        for (String[] c : cases) {
            String value = c[1];
            assertThatThrownBy(() -> {
                        switch (c[0]) {
                            case "region" -> MediaStoreConfiguration.region(value);
                            case "key" -> MediaStoreConfiguration.accessKeyId(value);
                            default -> MediaStoreConfiguration.secret(value);
                        }
                    })
                    .as("%s %s", c[0], value)
                    .isInstanceOf(IllegalStateException.class)
                    .message()
                    .startsWith("NORTHSTAR_MEDIA_STORE_")
                    .doesNotContain(value);
        }
        assertThatThrownBy(() -> MediaStoreConfiguration.endpoint("https://secret-host.example/x?token=abc"))
                .message()
                .doesNotContain("secret-host", "token=abc");
    }
}
