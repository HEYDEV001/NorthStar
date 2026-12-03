package com.northstar.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/**
 * Quiet hours (step 3.6a, workflow-spec.md section 8, P22): the next time a timer may fire, in the business's timezone,
 * for windows that cross midnight and ones that do not, at their edges, and on days the clocks change.
 */
class QuietHoursTests {

    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    @Test
    void theDefaultIsNinePmToNineAm() {
        assertThat(QuietHours.DEFAULT).isEqualTo(new QuietHours(LocalTime.of(21, 0), LocalTime.of(9, 0)));
    }

    @Test
    void P22_aWindowCrossingMidnightEndsTheNextMorningInTheBusinessesOwnTimezone() {
        QuietHours quiet = QuietHours.DEFAULT;

        assertThat(quiet.nextAllowed(Instant.parse("2099-01-15T16:30:00Z"), KOLKATA))
                .as("22:00 in Kolkata: quiet until 09:00 the next day")
                .isEqualTo(Instant.parse("2099-01-16T03:30:00Z"));
        assertThat(quiet.nextAllowed(Instant.parse("2099-01-15T22:30:00Z"), KOLKATA))
                .as("04:00 in Kolkata, after midnight: quiet until 09:00 the same day")
                .isEqualTo(Instant.parse("2099-01-16T03:30:00Z"));
        assertThat(quiet.nextAllowed(Instant.parse("2099-01-16T03:30:00Z"), KOLKATA))
                .as("09:00 is the end, so allowed")
                .isEqualTo(Instant.parse("2099-01-16T03:30:00Z"));
        assertThat(quiet.nextAllowed(Instant.parse("2099-01-15T15:29:00Z"), KOLKATA))
                .as("20:59 is allowed")
                .isEqualTo(Instant.parse("2099-01-15T15:29:00Z"));
        assertThat(quiet.nextAllowed(Instant.parse("2099-01-15T15:30:00Z"), KOLKATA))
                .as("21:00 is the start, so quiet")
                .isEqualTo(Instant.parse("2099-01-16T03:30:00Z"));

        assertThat(quiet.nextAllowed(Instant.parse("2099-01-15T16:30:00Z"), NEW_YORK))
                .as("the same instant is 11:30 in New York, which is allowed")
                .isEqualTo(Instant.parse("2099-01-15T16:30:00Z"));
        assertThat(quiet.nextAllowed(Instant.parse("2099-01-16T03:30:00Z"), NEW_YORK))
                .as("22:30 in New York (UTC-5 in January): 09:00 there the next day")
                .isEqualTo(Instant.parse("2099-01-16T14:00:00Z"));
    }

    @Test
    void P22_aWindowWithinOneDayEndsTheSameDay() {
        QuietHours lunch = new QuietHours(LocalTime.of(13, 0), LocalTime.of(14, 30));

        assertThat(lunch.isQuiet(LocalTime.of(12, 59))).isFalse();
        assertThat(lunch.isQuiet(LocalTime.of(13, 0))).isTrue();
        assertThat(lunch.isQuiet(LocalTime.of(14, 29))).isTrue();
        assertThat(lunch.isQuiet(LocalTime.of(14, 30))).isFalse();
        assertThat(lunch.isQuiet(LocalTime.of(23, 0))).isFalse();
        assertThat(lunch.nextAllowed(Instant.parse("2099-01-15T18:30:00Z"), NEW_YORK))
                .as("13:30 in New York: allowed again at 14:30")
                .isEqualTo(Instant.parse("2099-01-15T19:30:00Z"));
    }

    @Test
    void P22_onTheDaysTheClocksChangeTheEndIsTheLocalTimeThen() {
        QuietHours quiet = QuietHours.DEFAULT;

        // 8 March 2099: New York moves from UTC-5 to UTC-4 at 02:00.
        assertThat(quiet.nextAllowed(Instant.parse("2099-03-08T04:00:00Z"), NEW_YORK))
                .as("23:00 the night before, then 09:00 in daylight time")
                .isEqualTo(Instant.parse("2099-03-08T13:00:00Z"));
        QuietHours endsInTheGap = new QuietHours(LocalTime.of(22, 0), LocalTime.of(2, 30));
        assertThat(endsInTheGap.nextAllowed(Instant.parse("2099-03-08T05:00:00Z"), NEW_YORK))
                .as("an end the change skips moves later, to 03:30")
                .isEqualTo(Instant.parse("2099-03-08T07:30:00Z"));

        // 1 November 2099: New York moves from UTC-4 back to UTC-5 at 02:00, so 01:00-02:00 comes twice.
        QuietHours endsInTheRepeat = new QuietHours(LocalTime.of(22, 0), LocalTime.of(1, 30));
        assertThat(endsInTheRepeat.nextAllowed(Instant.parse("2099-11-01T05:15:00Z"), NEW_YORK))
                .as("01:15 the first time: 01:30 the first time")
                .isEqualTo(Instant.parse("2099-11-01T05:30:00Z"));
        assertThat(endsInTheRepeat.nextAllowed(Instant.parse("2099-11-01T06:15:00Z"), NEW_YORK))
                .as("01:15 the second time: 01:30 the second time")
                .isEqualTo(Instant.parse("2099-11-01T06:30:00Z"));
    }

    @Test
    void startAndEndAreDifferentWholeMinutes() {
        assertThatThrownBy(() -> new QuietHours(LocalTime.of(9, 0), LocalTime.of(9, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuietHours(LocalTime.of(9, 0, 30), LocalTime.of(21, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
