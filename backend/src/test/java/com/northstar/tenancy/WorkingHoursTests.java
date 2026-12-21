package com.northstar.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.tenancy.WorkingHours.Range;
import java.time.DayOfWeek;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Working hours (step 6.1b, workflow-spec.md section 5): the starting value, several ranges a day, closed days, 24:00,
 * and every rule a week must keep.
 */
class WorkingHoursTests {

    @Test
    void theStartingValueIsNineToNineEveryDay() {
        for (DayOfWeek day : DayOfWeek.values()) {
            assertThat(WorkingHours.DEFAULT.on(day)).containsExactly(Range.of("09:00", "21:00"));
        }
    }

    @Test
    void aDayMayHaveSeveralRangesOrNoneAndEndAtMidnight() {
        Map<DayOfWeek, List<Range>> days = week(List.of());
        days.put(DayOfWeek.MONDAY, List.of(Range.of("09:00", "13:00"), Range.of("14:00", "24:00")));
        WorkingHours hours = new WorkingHours(days);

        assertThat(hours.on(DayOfWeek.MONDAY)).extracting(Range::start).containsExactly("09:00", "14:00");
        assertThat(hours.on(DayOfWeek.MONDAY)).extracting(Range::end).containsExactly("13:00", "24:00");
        assertThat(hours.on(DayOfWeek.MONDAY).get(1).endMinute()).isEqualTo(1440);
        assertThat(hours.on(DayOfWeek.SUNDAY)).isEmpty();
        assertThat(WorkingHours.name(DayOfWeek.WEDNESDAY)).isEqualTo("wednesday");
        assertThat(hours).isEqualTo(new WorkingHours(days));
    }

    @Test
    void aRangeEndsAfterItStartsOnTheSameDay() {
        for (String[] bad : new String[][] {
            {"10:00", "10:00"},
            {"10:00", "09:00"},
            {"24:00", "24:00"},
            {"9:00", "10:00"},
            {"09:00", "24:01"},
            {"09:60", "10:00"},
            {null, "10:00"},
            {"09:00", null}
        }) {
            assertThatThrownBy(() -> Range.of(bad[0], bad[1]))
                    .as(bad[0] + " to " + bad[1])
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(Range.of("00:00", "00:01").startMinute()).isZero();
    }

    @Test
    void aWeeksRangesAreInOrderNeitherOverlappingNorTouchingWithADayOpen() {
        for (List<Range> bad : List.of(
                List.of(Range.of("09:00", "13:00"), Range.of("12:00", "18:00")),
                List.of(Range.of("09:00", "13:00"), Range.of("13:00", "18:00")),
                List.of(Range.of("14:00", "18:00"), Range.of("09:00", "13:00")))) {
            Map<DayOfWeek, List<Range>> days = week(List.of(Range.of("09:00", "17:00")));
            days.put(DayOfWeek.FRIDAY, bad);
            assertThatThrownBy(() -> new WorkingHours(days)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new WorkingHours(week(List.of())))
                .as("every day closed")
                .hasMessageContaining("open");
        Map<DayOfWeek, List<Range>> missing = week(List.of(Range.of("09:00", "17:00")));
        missing.remove(DayOfWeek.SATURDAY);
        assertThatThrownBy(() -> new WorkingHours(missing)).hasMessageContaining("every day");
    }

    @Test
    void aDayHasAtMostTenRanges() {
        List<Range> ten = java.util.stream.IntStream.range(0, 10)
                .mapToObj(hour -> new Range(hour * 60, hour * 60 + 30))
                .toList();
        Map<DayOfWeek, List<Range>> days = week(ten);
        assertThat(new WorkingHours(days).on(DayOfWeek.MONDAY)).hasSize(10);
        days.put(
                DayOfWeek.MONDAY,
                java.util.stream.Stream.concat(ten.stream(), java.util.stream.Stream.of(new Range(1380, 1410)))
                        .toList());
        assertThatThrownBy(() -> new WorkingHours(days)).hasMessageContaining("at most 10");
    }

    private static Map<DayOfWeek, List<Range>> week(List<Range> ranges) {
        Map<DayOfWeek, List<Range>> days = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) days.put(day, ranges);
        return days;
    }
}
