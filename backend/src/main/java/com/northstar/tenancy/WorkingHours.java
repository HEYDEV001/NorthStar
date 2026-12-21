package com.northstar.tenancy;

import java.time.DayOfWeek;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A business's working hours (step 6.1b; workflow-spec.md section 5, Scheduling settings): one weekly schedule in the
 * business's timezone. Each day has its ranges in order, neither overlapping nor touching (two touching ranges are one),
 * at most {@value #MAX_RANGES_PER_DAY}, or none for a closed day; at least one day is open. A range ends after it starts
 * on the same day; 24:00 is midnight at the day's end. {@link #DEFAULT} is the starting value every business has until
 * an admin changes it.
 */
public record WorkingHours(Map<DayOfWeek, List<Range>> days) {

    /** The most ranges a day has: a technical limit, not a business rule. */
    public static final int MAX_RANGES_PER_DAY = 10;

    /** The starting value: 09:00 to 21:00 every day (the inverse of the default quiet hours). */
    public static final WorkingHours DEFAULT = everyDay(Range.of("09:00", "21:00"));

    public WorkingHours {
        Objects.requireNonNull(days, "days");
        EnumMap<DayOfWeek, List<Range>> copy = new EnumMap<>(DayOfWeek.class);
        boolean open = false;
        for (DayOfWeek day : DayOfWeek.values()) {
            List<Range> ranges = days.get(day);
            if (ranges == null) throw new IllegalArgumentException("Working hours name every day of the week");
            if (ranges.size() > MAX_RANGES_PER_DAY) {
                throw new IllegalArgumentException("A day has at most " + MAX_RANGES_PER_DAY + " ranges");
            }
            Range previous = null;
            for (Range range : ranges) {
                Objects.requireNonNull(range, "range");
                if (previous != null && range.startMinute() <= previous.endMinute()) {
                    throw new IllegalArgumentException(
                            "A day's ranges are in order, and neither overlap nor touch (" + name(day) + ")");
                }
                previous = range;
            }
            open |= !ranges.isEmpty();
            copy.put(day, List.copyOf(ranges));
        }
        if (!open) throw new IllegalArgumentException("At least one day is open");
        days = Collections.unmodifiableMap(copy);
    }

    /** The same ranges every day. */
    public static WorkingHours everyDay(Range... ranges) {
        EnumMap<DayOfWeek, List<Range>> days = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) days.put(day, List.of(ranges));
        return new WorkingHours(days);
    }

    /** The day's ranges, in order; empty when it is closed. */
    public List<Range> on(DayOfWeek day) {
        return days.get(Objects.requireNonNull(day, "day"));
    }

    /** The day's name as the API and the stored value spell it: monday to sunday. */
    public static String name(DayOfWeek day) {
        return day.name().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * One range of a day, as minutes after midnight: the start from 0 to 1439, the end after it, up to 1440 (24:00).
     */
    public record Range(int startMinute, int endMinute) {

        private static final Pattern START = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");
        private static final Pattern END = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]|24:00");

        public Range {
            if (startMinute < 0 || startMinute >= 1440) throw new IllegalArgumentException("A start is 00:00 to 23:59");
            if (endMinute <= startMinute || endMinute > 1440) {
                throw new IllegalArgumentException("A range ends after it starts, on the same day");
            }
        }

        /** A range from two 24-hour HH:MM times; the end may be 24:00. */
        public static Range of(String start, String end) {
            if (start == null || !START.matcher(start).matches()) {
                throw new IllegalArgumentException("A start is a time as HH:MM, 00:00 to 23:59");
            }
            if (end == null || !END.matcher(end).matches()) {
                throw new IllegalArgumentException("An end is a time as HH:MM, up to 24:00");
            }
            return new Range(minutes(start), minutes(end));
        }

        public String start() {
            return text(startMinute);
        }

        public String end() {
            return text(endMinute);
        }

        private static int minutes(String time) {
            return Integer.parseInt(time.substring(0, 2)) * 60 + Integer.parseInt(time.substring(3));
        }

        private static String text(int minutes) {
            return String.format(java.util.Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
        }
    }
}
