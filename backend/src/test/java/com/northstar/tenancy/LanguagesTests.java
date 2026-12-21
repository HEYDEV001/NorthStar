package com.northstar.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The one language rule (step 4.5c, W5; workflow-spec.md section 11, How step 4.5c chooses the language). No Spring. */
class LanguagesTests {

    @Test
    void W5_hindiIsReadHoweverItIsWritten() {
        for (String hindi : List.of(
                "hi",
                "HI",
                " hi ",
                "hi-IN",
                "hi-in",
                "HI-Latn",
                "hindi",
                "Hindi",
                " HINDI\n",
                "हिन्दी",
                "हिंदी",
                " हिंदी ")) {
            assertThat(Languages.isHindi(hindi)).as(hindi).isTrue();
            assertThat(Languages.business(hindi, "en")).as(hindi).isEqualTo("Hindi");
            assertThat(Languages.business(null, hindi)).as(hindi).isEqualTo("Hindi");
        }
        for (String other :
                new String[] {null, "", " ", "en", "English", "hin", "hi_IN", "Hinglish", "हिंदी भाषा", "मराठी"}) {
            assertThat(Languages.isHindi(other)).as(String.valueOf(other)).isFalse();
        }
    }

    @Test
    void theStepsLanguageThenTheBusinesssThenEnglish() {
        assertThat(Languages.business("Marathi", "hi")).isEqualTo("Marathi");
        assertThat(Languages.business(null, "en-IN")).as("as written").isEqualTo("en-IN");
        assertThat(Languages.business(" ", "Tamil")).as("blank is not set").isEqualTo("Tamil");
        assertThat(Languages.business(null, null)).isEqualTo("English");
        assertThat(Languages.business("", " ")).isEqualTo("English");
    }

    @Test
    void W5_onlyALetterMakesATextDevanagari() {
        for (String devanagari : List.of("नमस्ते", "Hello जी", "2 दिन", "ॐ")) {
            assertThat(Languages.hasDevanagariLetter(devanagari)).as(devanagari).isTrue();
        }
        for (String other : List.of("", "namaste", "५००", "।", "₹500 🎥", "வணக்கம்", "નમસ્તે")) {
            assertThat(Languages.hasDevanagariLetter(other)).as(other).isFalse();
        }
    }
}
