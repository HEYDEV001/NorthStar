package com.northstar.tenancy.internal;

import com.northstar.tenancy.WorkingHours;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.DayOfWeek;
import java.util.EnumMap;
import java.util.List;

/**
 * The business's working hours as the API reads and writes them (step 6.1b): every day of the week, each a list of
 * {"start", "end"} ranges in order, an empty list for a closed day. A malformed time or a missing day is a 400
 * {@code validation_failed}; what only the whole week can say (order, overlaps, an open day) is a 400
 * {@code working_hours_invalid}.
 */
record WorkingHoursBody(
        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> monday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> tuesday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> wednesday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> thursday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> friday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> saturday,

        @NotNull @Size(max = WorkingHours.MAX_RANGES_PER_DAY)
        List<@NotNull @Valid Hours> sunday) {

    /** One range: 24-hour HH:MM times, the end up to 24:00. */
    record Hours(
            @NotNull @Pattern(regexp = "([01][0-9]|2[0-3]):[0-5][0-9]")
            String start,

            @NotNull @Pattern(regexp = "([01][0-9]|2[0-3]):[0-5][0-9]|24:00")
            String end) {}

    /** The request as working hours; IllegalArgumentException when the week breaks a rule. */
    WorkingHours toWorkingHours() {
        EnumMap<DayOfWeek, List<WorkingHours.Range>> days = new EnumMap<>(DayOfWeek.class);
        days.put(DayOfWeek.MONDAY, ranges(monday));
        days.put(DayOfWeek.TUESDAY, ranges(tuesday));
        days.put(DayOfWeek.WEDNESDAY, ranges(wednesday));
        days.put(DayOfWeek.THURSDAY, ranges(thursday));
        days.put(DayOfWeek.FRIDAY, ranges(friday));
        days.put(DayOfWeek.SATURDAY, ranges(saturday));
        days.put(DayOfWeek.SUNDAY, ranges(sunday));
        return new WorkingHours(days);
    }

    static WorkingHoursBody of(WorkingHours hours) {
        return new WorkingHoursBody(
                hours(hours, DayOfWeek.MONDAY),
                hours(hours, DayOfWeek.TUESDAY),
                hours(hours, DayOfWeek.WEDNESDAY),
                hours(hours, DayOfWeek.THURSDAY),
                hours(hours, DayOfWeek.FRIDAY),
                hours(hours, DayOfWeek.SATURDAY),
                hours(hours, DayOfWeek.SUNDAY));
    }

    private static List<WorkingHours.Range> ranges(List<Hours> hours) {
        return hours.stream()
                .map(each -> WorkingHours.Range.of(each.start(), each.end()))
                .toList();
    }

    private static List<Hours> hours(WorkingHours hours, DayOfWeek day) {
        return hours.on(day).stream()
                .map(range -> new Hours(range.start(), range.end()))
                .toList();
    }
}
