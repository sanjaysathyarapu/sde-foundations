package foundations.e020_scheduling_time;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** Time rules for a once-a-day job: scheduled in one zone, judged by another. */
public final class DailySchedule {
    private DailySchedule() {}

    /** The calendar day an instant falls on in a zone. One instant can be two different "todays". */
    public static LocalDate dayIn(Instant t, ZoneId zone) {
        return t.atZone(zone).toLocalDate();
    }

    /** Next run of "every day at {@code time} in {@code zone}", strictly after {@code after}. */
    public static ZonedDateTime nextRun(Instant after, LocalTime time, ZoneId zone) {
        LocalDate d = dayIn(after, zone);
        while (true) {
            // ZonedDateTime.of resolves a DST gap by moving forward by the gap's length (02:30 -> 03:30),
            // and an overlap by taking the earlier offset, so 01:30 on fall-back day maps to one instant.
            ZonedDateTime candidate = ZonedDateTime.of(d, time, zone);
            if (candidate.toInstant().isAfter(after)) return candidate;
            d = d.plusDays(1);   // step in calendar days, not 24-hour durations: a local day can be 23 or 25 h
        }
    }

    /** When the given UTC day ends, as wall-clock time in {@code zone}. */
    public static ZonedDateTime utcDayEndIn(LocalDate utcDay, ZoneId zone) {
        return utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).withZoneSameInstant(zone);
    }

    /** A cron time fixed in UTC, as seen in a local zone on a given day. It moves when the zone's offset does. */
    public static LocalTime utcTimeSeenIn(LocalDate day, LocalTime utcTime, ZoneId zone) {
        return ZonedDateTime.of(day, utcTime, ZoneOffset.UTC).withZoneSameInstant(zone).toLocalTime();
    }

    /**
     * True if work done at {@code t} counts for the local "today" in a system that buckets by UTC day,
     * with at least {@code margin} to spare before that UTC day ends.
     */
    public static boolean countsForLocalToday(Instant t, ZoneId zone, Duration margin) {
        LocalDate local = dayIn(t, zone);
        LocalDate utc = dayIn(t, ZoneOffset.UTC);
        // West of UTC the two calendars agree only from local midnight until the UTC day ends.
        if (!local.equals(utc)) return false;
        Instant utcDayEnd = utc.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return t.plus(margin).isBefore(utcDayEnd);   // the margin absorbs scheduler delay and slow CI
    }
}
