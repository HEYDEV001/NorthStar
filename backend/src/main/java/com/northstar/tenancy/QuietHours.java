package com.northstar.tenancy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * A business's quiet hours (workflow-spec.md section 8, step 3.6a): from {@code start} up to {@code end}, local times in
 * the business's timezone. A window whose start is later than its end crosses midnight (the default, 21:00 to 09:00).
 * The start is quiet, the end is not.
 */
public record QuietHours(LocalTime start, LocalTime end) {

    /** The default when the business has set none: 21:00 to 09:00 (section 8). */
    public static final QuietHours DEFAULT = new QuietHours(LocalTime.of(21, 0), LocalTime.of(9, 0));

    public QuietHours {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (start.equals(end)) throw new IllegalArgumentException("Quiet hours start and end differ");
        if (start.getSecond() != 0 || start.getNano() != 0 || end.getSecond() != 0 || end.getNano() != 0) {
            throw new IllegalArgumentException("Quiet hours are whole minutes");
        }
    }

    /** Whether this local time is quiet. */
    public boolean isQuiet(LocalTime time) {
        Objects.requireNonNull(time, "time");
        if (start.isBefore(end)) return !time.isBefore(start) && time.isBefore(end);
        return !time.isBefore(start) || time.isBefore(end);
    }

    /**
     * The first time at or after {@code at} that is not quiet in {@code zone}: {@code at} itself, or the end of the quiet
     * hours it falls in. On a day the clocks change, the end is the local time as the zone has it then; a time the
     * change skips moves later, to the first time after it.
     */
    public Instant nextAllowed(Instant at, ZoneId zone) {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(zone, "zone");
        ZonedDateTime local = at.atZone(zone);
        if (!isQuiet(local.toLocalTime())) return at;
        // In a window crossing midnight, a time at or after the start ends tomorrow; any other quiet time ends today.
        LocalDate day = !start.isBefore(end) && !local.toLocalTime().isBefore(start)
                ? local.toLocalDate().plusDays(1)
                : local.toLocalDate();
        ZonedDateTime ends = ZonedDateTime.of(day, end, zone);
        if (ends.toInstant().isAfter(at)) return ends.toInstant();
        // In an hour the clocks repeat, at may be in its second pass: the end is then the second pass's.
        Instant later = ends.withLaterOffsetAtOverlap().toInstant();
        return later.isAfter(at)
                ? later
                : ZonedDateTime.of(day.plusDays(1), end, zone).toInstant();
    }
}
