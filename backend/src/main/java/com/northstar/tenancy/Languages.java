package com.northstar.tenancy;

import java.util.Locale;
import java.util.Set;

/**
 * The one rule for a business's language (step 4.5c, W5; workflow-spec.md section 11, How step 4.5c chooses the
 * language), read by the AI's prompt and the holding message alike, so the two never disagree. Pure: the texts it reads
 * are the business's and the client's, and are never logged or kept.
 */
public final class Languages {

    /** The language when nothing names one. */
    public static final String ENGLISH = "English";

    /** What every way of writing Hindi as a setting is read as. */
    public static final String HINDI = "Hindi";

    // Both usual spellings of the word in Devanagari.
    private static final Set<String> HINDI_NAMES = Set.of("hi", "hindi", "हिन्दी", "हिंदी");

    private Languages() {}

    /**
     * The business's language: the {@code qualify} step's {@code language} if set, else the business's {@code locale},
     * else {@value #ENGLISH}; blank is not set. {@value #HINDI} for any value that is Hindi, any other value as written.
     */
    public static String business(String step, String locale) {
        String language = set(step) ? step : locale;
        if (!set(language)) return ENGLISH;
        return isHindi(language) ? HINDI : language;
    }

    /**
     * Whether a language setting is Hindi: trimmed and ignoring case, {@code hi}, {@code hi-} and anything, {@code hindi},
     * {@code हिन्दी} or {@code हिंदी}. False for null.
     */
    public static boolean isHindi(String language) {
        if (language == null) return false;
        String value = language.strip().toLowerCase(Locale.ROOT);
        return HINDI_NAMES.contains(value) || value.startsWith("hi-");
    }

    /** Whether the text has a Devanagari letter; its digits, signs and punctuation are not letters. */
    public static boolean hasDevanagariLetter(String text) {
        return text.codePoints()
                .anyMatch(c ->
                        Character.isLetter(c) && Character.UnicodeScript.of(c) == Character.UnicodeScript.DEVANAGARI);
    }

    private static boolean set(String language) {
        return language != null && !language.isBlank();
    }
}
