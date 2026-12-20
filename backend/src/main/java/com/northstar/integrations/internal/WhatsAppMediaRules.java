package com.northstar.integrations.internal;

import com.northstar.contacts.InboundMessageType;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What a media download takes (step 4.5a; integration-specs.md section 2, How step 4.5a downloads and stores media):
 * the types allowed for each kind of message, as Meta lists them, with the kind's size cap, the stored extension, and
 * the checks on the bytes. A pure class: no I/O, nothing logged.
 *
 * <ul>
 *   <li>Images ({@code image}): {@code image/jpeg} and {@code image/png}, up to {@value #IMAGE_CAP} bytes (5 MB).
 *   <li>Voice notes ({@code audio}): {@code audio/ogg} (Opus), {@code audio/mpeg}, {@code audio/mp4}, {@code audio/aac}
 *       and {@code audio/amr}, up to {@value #AUDIO_CAP} bytes (16 MB).
 * </ul>
 *
 * A type is compared by its base, case ignored, parameters such as {@code codecs=opus} dropped, and stored that way.
 */
final class WhatsAppMediaRules {

    /** Meta's 5 MB, in bytes, as Meta counts megabytes for media. */
    static final int IMAGE_CAP = 5 * 1024 * 1024;

    /** Meta's 16 MB. */
    static final int AUDIO_CAP = 16 * 1024 * 1024;

    /** The allowed types of each kind, and the extension each is stored with. */
    private static final Map<InboundMessageType, Map<String, String>> TYPES = Map.of(
            InboundMessageType.IMAGE,
            Map.of("image/jpeg", "jpg", "image/png", "png"),
            InboundMessageType.AUDIO,
            Map.of(
                    "audio/ogg",
                    "ogg",
                    "audio/mpeg",
                    "mp3",
                    "audio/mp4",
                    "m4a",
                    "audio/aac",
                    "aac",
                    "audio/amr",
                    "amr"));

    private static final Pattern HEX_SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern BASE64_SHA256 = Pattern.compile("[A-Za-z0-9+/]{43}=");

    private WhatsAppMediaRules() {}

    /** Whether messages of this kind are downloaded: voice notes and images only (W4). */
    static boolean downloads(InboundMessageType type) {
        return TYPES.containsKey(type);
    }

    /** Every allowed type of every kind: what db/bootstrap/storage.sql's bucket must take, no more. */
    static Set<String> allowedTypes() {
        Set<String> types = new TreeSet<>();
        TYPES.values().forEach(kind -> types.addAll(kind.keySet()));
        return Set.copyOf(types);
    }

    /** The kind's size cap in bytes. */
    static int cap(InboundMessageType type) {
        return type == InboundMessageType.IMAGE ? IMAGE_CAP : AUDIO_CAP;
    }

    /** The type's base, lower case, no parameters, if it is allowed for this kind of message. */
    static Optional<String> allowedType(InboundMessageType kind, String metaType) {
        if (metaType == null) return Optional.empty();
        int parameters = metaType.indexOf(';');
        String base = (parameters < 0 ? metaType : metaType.substring(0, parameters))
                .strip()
                .toLowerCase(Locale.ROOT);
        return TYPES.getOrDefault(kind, Map.of()).containsKey(base) ? Optional.of(base) : Optional.empty();
    }

    /** The extension a file of this allowed type is stored with. */
    static String extension(InboundMessageType kind, String allowedType) {
        String extension = TYPES.getOrDefault(kind, Map.of()).get(allowedType);
        if (extension == null) throw new IllegalArgumentException("Not an allowed type");
        return extension;
    }

    /**
     * Whether the bytes' SHA-256 is Meta's {@code sha256}, given as 64 hex digits or as the base64 of the 32 bytes. Meta
     * sending none, or one in neither form, is not a mismatch: there is nothing to compare.
     */
    static boolean checksumMatches(byte[] bytes, String metaSha256) {
        if (metaSha256 == null) return true;
        byte[] expected;
        if (HEX_SHA256.matcher(metaSha256).matches()) {
            expected = HexFormat.of().parseHex(metaSha256.toLowerCase(Locale.ROOT));
        } else if (BASE64_SHA256.matcher(metaSha256).matches()) {
            expected = Base64.getDecoder().decode(metaSha256);
        } else {
            return true;
        }
        try {
            return MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(bytes), expected);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether Meta's {@code sha256} is in a form {@link #checksumMatches} compares. */
    static boolean checksumGiven(String metaSha256) {
        return metaSha256 != null
                && (HEX_SHA256.matcher(metaSha256).matches()
                        || BASE64_SHA256.matcher(metaSha256).matches());
    }

    /**
     * Whether the file's first bytes are its type's: JPEG {@code FF D8 FF}; PNG's 8-byte signature; Ogg {@code OggS};
     * MP3 an {@code ID3} tag or an MPEG frame's sync bits; MP4 {@code ftyp} at byte 4; AMR {@code #!AMR}; AAC an ADTS
     * header ({@code FFF} and layer 0).
     */
    static boolean contentMatches(String allowedType, byte[] bytes) {
        return switch (allowedType) {
            case "image/jpeg" -> starts(bytes, 0xFF, 0xD8, 0xFF);
            case "image/png" -> starts(bytes, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A);
            case "audio/ogg" -> starts(bytes, 'O', 'g', 'g', 'S');
            case "audio/mpeg" ->
                starts(bytes, 'I', 'D', '3')
                        || (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xE0) == 0xE0);
            case "audio/mp4" ->
                bytes.length >= 8 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p';
            case "audio/amr" -> starts(bytes, '#', '!', 'A', 'M', 'R');
            case "audio/aac" -> bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xF6) == 0xF0;
            default -> false;
        };
    }

    private static boolean starts(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) return false;
        }
        return true;
    }
}
