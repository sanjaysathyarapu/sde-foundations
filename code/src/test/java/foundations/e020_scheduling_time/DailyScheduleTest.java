package foundations.e020_scheduling_time;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class DailyScheduleTest {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final Duration MARGIN = Duration.ofMinutes(30);

    private static Instant at(String localDateTime) {
        return ZonedDateTime.of(LocalDateTime.parse(localDateTime), LA).toInstant();
    }

    @Test
    void oneInstantIsTwoDifferentDays() {
        Instant t = Instant.parse("2026-12-31T00:30:00Z");   // 16:30 PST on Dec 30
        assertEquals(LocalDate.of(2026, 12, 30), DailySchedule.dayIn(t, LA));
        assertEquals(LocalDate.of(2026, 12, 31), DailySchedule.dayIn(t, ZoneOffset.UTC));
    }

    @Test
    void theUtcDayEndsAt4pmInWinterAnd5pmInSummer() {
        assertEquals(LocalTime.of(16, 0), DailySchedule.utcDayEndIn(LocalDate.of(2026, 12, 30), LA).toLocalTime());
        assertEquals(LocalTime.of(17, 0), DailySchedule.utcDayEndIn(LocalDate.of(2026, 7, 15), LA).toLocalTime());
    }

    @Test
    void aCronFixedInUtcDriftsAnHourInLocalTime() {
        LocalTime utc = LocalTime.of(17, 45);   // "45 17 * * *" on a UTC scheduler
        assertEquals(LocalTime.of(9, 45), DailySchedule.utcTimeSeenIn(LocalDate.of(2026, 12, 30), utc, LA));
        assertEquals(LocalTime.of(10, 45), DailySchedule.utcTimeSeenIn(LocalDate.of(2026, 7, 15), utc, LA));
    }

    @Test
    void aRunInsideTheSpringForwardGapMovesForward() {
        // 2026-03-08: clocks jump from 02:00 PST to 03:00 PDT, so 02:30 never happens.
        ZonedDateTime run = DailySchedule.nextRun(at("2026-03-08T00:00"), LocalTime.of(2, 30), LA);
        assertEquals(ZonedDateTime.parse("2026-03-08T03:30-07:00[America/Los_Angeles]"), run);
    }

    @Test
    void aRunInsideTheFallBackOverlapHappensOnce() {
        // 2026-11-01: 01:00-02:00 happens twice (PDT, then PST). The job must run in only one of them.
        ZonedDateTime first = DailySchedule.nextRun(Instant.parse("2026-11-01T07:00:00Z"), LocalTime.of(1, 30), LA);
        assertEquals(ZoneOffset.ofHours(-7), first.getOffset());   // the earlier offset
        ZonedDateTime second = DailySchedule.nextRun(first.toInstant(), LocalTime.of(1, 30), LA);
        assertEquals(LocalDate.of(2026, 11, 2), second.toLocalDate());   // not 01:30 PST the same night
    }

    @Test
    void aLocalDayIsNotAlways24Hours() {
        ZonedDateTime sat = DailySchedule.nextRun(at("2026-03-07T00:00"), LocalTime.of(9, 45), LA);
        ZonedDateTime sun = DailySchedule.nextRun(sat.toInstant(), LocalTime.of(9, 45), LA);
        assertEquals(Duration.ofHours(23), Duration.between(sat, sun));
        ZonedDateTime oct31 = DailySchedule.nextRun(at("2026-10-31T00:00"), LocalTime.of(9, 45), LA);
        ZonedDateTime nov1 = DailySchedule.nextRun(oct31.toInstant(), LocalTime.of(9, 45), LA);
        assertEquals(Duration.ofHours(25), Duration.between(oct31, nov1));
    }

    @Test
    void workCountsOnlyInsideTheWindowWhereBothCalendarsAgree() {
        assertTrue(DailySchedule.countsForLocalToday(at("2026-12-30T15:00"), LA, MARGIN));
        assertFalse(DailySchedule.countsForLocalToday(at("2026-12-30T15:45"), LA, MARGIN));   // inside the margin
        assertFalse(DailySchedule.countsForLocalToday(at("2026-12-30T16:30"), LA, MARGIN));   // already UTC Dec 31
        assertTrue(DailySchedule.countsForLocalToday(at("2026-07-15T16:15"), LA, MARGIN));    // summer: ends 17:00
    }
}
