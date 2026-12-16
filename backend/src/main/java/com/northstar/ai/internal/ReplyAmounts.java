package com.northstar.ai.internal;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a reply states an amount (step 4.4b, workflow-spec.md section 11, How step 4.4b checks and sends a reply):
 * the AI never states one, its client's own budget included, and this does not rely on the prompt for it. Fixed rules,
 * read over the whole text in English, Hindi and Hindi in Latin letters, with any script's digits as digits; they err
 * towards refusing. Pure, so it is tested as a table. The text is never logged or kept.
 *
 * <p>In order: an amount by its currency, unit or percentage anywhere in the text; then, with the dates and phone
 * numbers taken out, grouped thousands and any other number of 4 to 7 digits that is not a year.
 */
final class ReplyAmounts {

    // A word's edges: no letter or vowel sign beside it, but a digit may be (Rs500, 500rs).
    private static final String START = "(?<![\\p{L}\\p{M}])";
    private static final String END = "(?![\\p{L}\\p{M}])";

    private static final String CURRENCY = "(?:\\p{Sc}|" + START + "(?:rs|रु)" + END + "\\.?|" + START
            + "(?:inr|rupees?|rupaye|rupaya|rupaiya|rupaiye|rupiya|rupya|rupay|paise|paisa|usd|dollars?|bucks?"
            + "|eur|euros?|gbp|pounds?|aed|dirhams?|रुपये|रुपए|रुपया|रुपयों|रुपयो|रुपे|पैसे|पैसा)" + END + ")";

    private static final String NUMBER_WORD = START
            + "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen"
            + "|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|sau|सौ)"
            + END;

    private static final String NUMBER = "(?:\\d|" + NUMBER_WORD + ")";

    // What may stand between a number and its currency or percentage: "Rs. 500", "₹ -500", "500 (INR)", "rupees only
    // 500". Never a sentence's end or a line break.
    private static final String GAP = "[ :=(+\\-]{0,4}(?:" + START
            + "(?:only|just|about|around|approx\\.?|approximately|roughly|nearly|almost|under|over|upto|up to|or so|of"
            + "|indian)" + END + " ?){0,2}";

    // Amounts in themselves, with or without a number.
    private static final String MAGNITUDE = START
            + "(?:lakhs?|lacs?|lakhon|crores?|karod|karore?|thousand|million|billion|hazaar|hazar|hajaar|hajar"
            + "|लाख|लाखों|करोड़|करोड|करोड़ों|हज़ार|हजार|हज़ारों|हजारों)" + END;

    private static final String PERCENT =
            "(?:%|" + START + "(?:percent|percentage|per cent|pct|fisadi|प्रतिशत|फीसदी|फ़ीसदी)" + END + ")";

    private static final Pattern BY_UNIT = Pattern.compile(normalised(CURRENCY + GAP + NUMBER
            + "|" + NUMBER + GAP + CURRENCY
            + "|" + MAGNITUDE
            + "|" + NUMBER + " ?(?:thousands|millions|billions)" + END
            + "|" + NUMBER + "[ \\-]?" + PERCENT
            // 50k, 2 L, 1.5 Cr; and 500/-.
            + "|\\d ?(?:k|l|crs?)" + END
            + "|\\d ?/-"));

    // A whole number starts and ends where no digit, or separator with a digit, continues it.
    private static final String OPEN = "(?<![\\d])(?<!\\d[.,'])";
    private static final String CLOSE = "(?!\\d)(?![.,']\\d)";

    private static final String YEAR = "(?:19(?!00)|20(?!00))\\d{2}";

    /** 2026-12-20, 20/12/2026, 20.12.26: taken out whole, so a dotted date is not read as grouped thousands. */
    private static final Pattern DATE = Pattern.compile(OPEN
            + "(?:" + YEAR + "([-/.])(?:0?[1-9]|1[0-2])\\1(?:0?[1-9]|[12]\\d|3[01])"
            + "|(?:0?[1-9]|[12]\\d|3[01])([-/.])(?:0?[1-9]|1[0-2])\\2(?:" + YEAR + "|\\d{2}))" + CLOSE);

    /** Phone numbers as they are usually written; a run of 8 digits or more needs no shape, as it is never refused. */
    private static final Pattern PHONE = Pattern.compile(
            // With a country code: 8 to 15 digits, each with at most one separator before it.
            "(?<!\\d)\\+[1-9](?:[ \\-]?\\(?\\d\\)?){7,14}" + CLOSE
                    // With a leading 0 (a trunk or 00 prefix, or a city's code): 9 to 14 digits, never an amount.
                    + "|" + OPEN + "\\(?0(?:\\)?[ \\-]?\\d){8,13}" + CLOSE
                    // Toll free: 1800 and 1860.
                    + "|" + OPEN + "18[06]0[ \\-](?:\\d{2,3}[ \\-]\\d{3,4}|\\d{6,7})" + CLOSE
                    // An Indian mobile in groups; two halves that both end in 0 are a price range (60000-70000).
                    + "|" + OPEN + "(?:91[ \\-])?[6-9](?!\\d{3}0[ \\-]\\d{4}0)\\d{4}[ \\-]\\d{5}" + CLOSE
                    + "|" + OPEN + "(?:91[ \\-])?[6-9](?!\\d{2}0[ \\-]\\d{5}0)\\d{3}[ \\-]\\d{6}" + CLOSE
                    + "|" + OPEN + "(?:91[ \\-])?[6-9]\\d{2}[ \\-]\\d{3}[ \\-]\\d{4}" + CLOSE
                    + "|" + OPEN + "(?:91[ \\-])?[6-9]\\d{3}[ \\-]\\d{3}[ \\-]\\d{3}" + CLOSE);

    /** 50,000, 1,50,000, 1 50 000, 50.000, 50'000: the last group is of three digits. */
    private static final Pattern GROUPED =
            Pattern.compile("(?<!\\d)(?<!\\d[.,'])[1-9]\\d{0,2}(?:[ ,.']\\d{2,3})*[ ,.']\\d{3}(?!\\d)");

    private static final Pattern BARE = Pattern.compile("(?<!\\d)\\d{4,7}(?!\\d)");

    private static final Pattern WHOLE_YEAR = Pattern.compile(YEAR);

    private ReplyAmounts() {}

    /** Whether the text states an amount. */
    static boolean states(String reply) {
        String text = plain(reply);
        if (BY_UNIT.matcher(text).find()) return true;
        // A mark that is no digit, space or separator, so what is left on each side never joins into one number.
        text = DATE.matcher(text).replaceAll("#");
        text = PHONE.matcher(text).replaceAll("#");
        if (GROUPED.matcher(text).find()) return true;
        Matcher bare = BARE.matcher(text);
        while (bare.find()) {
            if (!WHOLE_YEAR.matcher(bare.group()).matches() || continues(text, bare.end())) return true;
        }
        return false;
    }

    /** Whether a decimal part follows: 2026.50 is no year. */
    private static boolean continues(String text, int end) {
        return end + 1 < text.length()
                && (text.charAt(end) == '.' || text.charAt(end) == ',')
                && Character.isDigit(text.charAt(end + 1));
    }

    /**
     * The text as the rules read it: one form of each character (a full-width digit or sign becomes the plain one), any
     * script's digit as 0 to 9, no invisible characters, WhatsApp's formatting marks removed, plain dashes, spaces and
     * apostrophes, in lower case.
     */
    private static String plain(String reply) {
        StringBuilder plain = new StringBuilder(reply.length());
        normalised(reply).codePoints().forEach(c -> {
            int type = Character.getType(c);
            int digit = type == Character.DECIMAL_DIGIT_NUMBER ? Character.digit(c, 10) : -1;
            if (digit >= 0) {
                plain.append((char) ('0' + digit));
            } else if (type == Character.FORMAT
                    || type == Character.ENCLOSING_MARK
                    || (c >= 0xFE00 && c <= 0xFE0F)
                    || c == '*'
                    || c == '_'
                    || c == '~'
                    || c == '`') {
                // Left out: invisible joiners, keycap emoji's parts, and *bold*, _italic_, ~struck~ and `code` marks.
                return;
            } else if (type == Character.DASH_PUNCTUATION || c == 0x2212) {
                plain.append('-');
            } else if (type == Character.SPACE_SEPARATOR || c == '\t') {
                plain.append(' ');
            } else if (c == 0x2018 || c == 0x2019) {
                plain.append('\'');
            } else {
                plain.appendCodePoint(Character.toLowerCase(c));
            }
        });
        return plain.toString();
    }

    /** Compatibility form, for the text and the rules alike: Hindi letters with a dot have more than one spelling. */
    private static String normalised(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC);
    }
}
