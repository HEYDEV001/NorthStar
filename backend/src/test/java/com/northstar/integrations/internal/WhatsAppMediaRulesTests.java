package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.contacts.InboundMessageType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * What a media download takes (step 4.5a; integration-specs.md section 2, How step 4.5a downloads and stores media):
 * the kinds downloaded, the types and caps, the checksum forms and the first bytes of each type.
 */
class WhatsAppMediaRulesTests {

    @Test
    void W4_onlyVoiceNotesAndImagesAreDownloaded() {
        assertThat(Arrays.stream(InboundMessageType.values()).filter(WhatsAppMediaRules::downloads))
                .containsExactlyInAnyOrder(InboundMessageType.AUDIO, InboundMessageType.IMAGE);
    }

    @Test
    void eachKindTakesItsOwnTypesByTheirBaseCaseIgnored() {
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.IMAGE, "image/jpeg"))
                .contains("image/jpeg");
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.IMAGE, " Image/PNG "))
                .contains("image/png");
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.AUDIO, "audio/ogg; codecs=opus"))
                .contains("audio/ogg");
        for (String type : new String[] {"audio/mpeg", "audio/mp4", "audio/aac", "audio/amr"}) {
            assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.AUDIO, type))
                    .as(type)
                    .contains(type);
        }
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.IMAGE, "audio/ogg"))
                .as("a voice note's type on an image")
                .isEmpty();
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.AUDIO, "image/jpeg"))
                .isEmpty();
        for (String type : new String[] {
            "image/webp",
            "image/gif",
            "image/svg+xml",
            "application/pdf",
            "video/mp4",
            "text/html",
            "",
            "image/",
            "image/jpeg2",
            null
        }) {
            assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.IMAGE, type))
                    .as(String.valueOf(type))
                    .isEmpty();
            assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.AUDIO, type))
                    .as(String.valueOf(type))
                    .isEmpty();
        }
        assertThat(WhatsAppMediaRules.allowedType(InboundMessageType.DOCUMENT, "application/pdf"))
                .isEmpty();
    }

    @Test
    void capsAreMetasFiveAndSixteenMegabytes() {
        assertThat(WhatsAppMediaRules.cap(InboundMessageType.IMAGE)).isEqualTo(5 * 1024 * 1024);
        assertThat(WhatsAppMediaRules.cap(InboundMessageType.AUDIO)).isEqualTo(16 * 1024 * 1024);
    }

    @Test
    void eachTypeHasItsExtension() {
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.IMAGE, "image/jpeg"))
                .isEqualTo("jpg");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.IMAGE, "image/png"))
                .isEqualTo("png");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.AUDIO, "audio/ogg"))
                .isEqualTo("ogg");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.AUDIO, "audio/mpeg"))
                .isEqualTo("mp3");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.AUDIO, "audio/mp4"))
                .isEqualTo("m4a");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.AUDIO, "audio/aac"))
                .isEqualTo("aac");
        assertThat(WhatsAppMediaRules.extension(InboundMessageType.AUDIO, "audio/amr"))
                .isEqualTo("amr");
        assertThatThrownBy(() -> WhatsAppMediaRules.extension(InboundMessageType.IMAGE, "audio/ogg"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theBucketTakesExactlyTheDownloadsTypesAndLargestCap() throws IOException {
        String script = Files.readString(Path.of("../db/bootstrap/storage.sql"));
        String insert = script.substring(script.indexOf("insert into storage.buckets"), script.indexOf("on conflict"));
        Matcher types = Pattern.compile("array\\[([^]]*)]").matcher(insert);
        assertThat(types.find()).isTrue();
        Set<String> bucketTypes = Arrays.stream(types.group(1).split(","))
                .map(type -> type.strip().replace("'", ""))
                .collect(Collectors.toSet());

        assertThat(bucketTypes).isEqualTo(WhatsAppMediaRules.allowedTypes());
        int largest = Math.max(WhatsAppMediaRules.IMAGE_CAP, WhatsAppMediaRules.AUDIO_CAP);
        assertThat(insert).contains("false, " + largest + ",");
    }

    @Test
    void aChecksumIsComparedAsHexOrBase64() throws NoSuchAlgorithmException {
        byte[] bytes = "a voice note".getBytes(StandardCharsets.UTF_8);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        String hex = HexFormat.of().formatHex(digest);
        String base64 = Base64.getEncoder().encodeToString(digest);

        assertThat(WhatsAppMediaRules.checksumMatches(bytes, hex)).isTrue();
        assertThat(WhatsAppMediaRules.checksumMatches(bytes, hex.toUpperCase())).isTrue();
        assertThat(WhatsAppMediaRules.checksumMatches(bytes, base64)).isTrue();
        assertThat(WhatsAppMediaRules.checksumGiven(hex)).isTrue();
        assertThat(WhatsAppMediaRules.checksumGiven(base64)).isTrue();

        byte[] other = "another voice note".getBytes(StandardCharsets.UTF_8);
        assertThat(WhatsAppMediaRules.checksumMatches(other, hex)).isFalse();
        assertThat(WhatsAppMediaRules.checksumMatches(other, base64)).isFalse();
    }

    @Test
    void noChecksumOrOneInNeitherFormIsNotAMismatch() {
        byte[] bytes = {1, 2, 3};
        for (String sha :
                new String[] {null, "", "abc", "z".repeat(64), "not base64 at all but forty-four chars long!"}) {
            assertThat(WhatsAppMediaRules.checksumMatches(bytes, sha))
                    .as(String.valueOf(sha))
                    .isTrue();
            assertThat(WhatsAppMediaRules.checksumGiven(sha))
                    .as(String.valueOf(sha))
                    .isFalse();
        }
    }

    @Test
    void theFirstBytesMustBeTheTypes() {
        assertThat(WhatsAppMediaRules.contentMatches("image/jpeg", bytes(0xFF, 0xD8, 0xFF, 0xE0)))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("image/png", bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/ogg", bytes('O', 'g', 'g', 'S', 0)))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/mpeg", bytes('I', 'D', '3', 4)))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/mpeg", bytes(0xFF, 0xFB, 0x90)))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/mp4", bytes(0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M')))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/amr", bytes('#', '!', 'A', 'M', 'R', '\n')))
                .isTrue();
        assertThat(WhatsAppMediaRules.contentMatches("audio/aac", bytes(0xFF, 0xF1, 0x50)))
                .isTrue();

        assertThat(WhatsAppMediaRules.contentMatches("image/jpeg", bytes(0x89, 'P', 'N', 'G')))
                .as("a PNG called a JPEG")
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("image/png", "<svg>".getBytes(StandardCharsets.UTF_8)))
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("audio/ogg", "<html>".getBytes(StandardCharsets.UTF_8)))
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("audio/mp4", bytes(0, 0, 0, 0x20, 'm', 'o', 'o')))
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("audio/aac", bytes(0xFF, 0xFB)))
                .as("an MP3 frame is not ADTS (layer bits)")
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("image/jpeg", bytes(0xFF, 0xD8)))
                .as("too short")
                .isFalse();
        assertThat(WhatsAppMediaRules.contentMatches("application/pdf", bytes('%', 'P', 'D', 'F')))
                .isFalse();
    }

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) bytes[i] = (byte) values[i];
        return bytes;
    }
}
