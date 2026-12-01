package de.oberdorf_itc.acs.domain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.oberdorf_itc.acs.ldap.model.Rule;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class RuleEvaluatorTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    private RuleEvaluator evaluatorAt(LocalDateTime when) {
        Instant fixed = when.atZone(UTC).toInstant();
        return new RuleEvaluator(Clock.fixed(fixed, UTC));
    }

    private RuleEvaluator evaluatorAt(String iso) {
        return evaluatorAt(LocalDateTime.parse(iso));
    }

    private Rule rule(String date, String time, String weekday, Integer div, Integer off) {
        return new Rule("cn=r,dc=x", "r", date, time, weekday, div, off);
    }

    @Test
    void unsetAttributesMeanNoLimitation() {
        RuleEvaluator ev = evaluatorAt("2026-12-01T10:00:00");

        RuleEvaluator.Result r = ev.evaluate(rule(null, null, null, null, null));

        assertTrue(r.passed());
        assertTrue(r.warnings().isEmpty());
    }

    @Test
    void dateFrameInclusiveStart() {
        RuleEvaluator ev = evaluatorAt("2026-01-01T12:00:00");

        assertTrue(ev.evaluate(rule("20260101-20261231", null, null, null, null)).passed());
    }

    @Test
    void dateFrameInclusiveEnd() {
        RuleEvaluator ev = evaluatorAt("2026-12-31T23:59:59");

        assertTrue(ev.evaluate(rule("20260101-20261231", null, null, null, null)).passed());
    }

    @Test
    void dateFrameBeforeStartFails() {
        RuleEvaluator ev = evaluatorAt("2025-12-31T23:59:59");

        assertFalse(ev.evaluate(rule("20260101-20261231", null, null, null, null)).passed());
    }

    @Test
    void dateFrameAfterEndFails() {
        RuleEvaluator ev = evaluatorAt("2027-01-01T00:00:00");

        assertFalse(ev.evaluate(rule("20260101-20261231", null, null, null, null)).passed());
    }

    @Test
    void dateFrameUnparsableFailsWithWarning() {
        RuleEvaluator ev = evaluatorAt("2026-06-15T12:00:00");

        RuleEvaluator.Result r = ev.evaluate(rule("not-a-date", null, null, null, null));

        assertFalse(r.passed());
        assertFalse(r.warnings().isEmpty());
    }

    @Test
    void timeFrameInclusiveBoundaries() {
        RuleEvaluator startEv = evaluatorAt("2026-06-15T08:00:00");
        RuleEvaluator endEv = evaluatorAt("2026-06-15T18:00:00");

        assertTrue(startEv.evaluate(rule(null, "0800-1800", null, null, null)).passed());
        assertTrue(endEv.evaluate(rule(null, "0800-1800", null, null, null)).passed());
    }

    @Test
    void timeFrameOutsideWindowFails() {
        RuleEvaluator before = evaluatorAt("2026-06-15T07:59:00");
        RuleEvaluator after = evaluatorAt("2026-06-15T18:01:00");

        assertFalse(before.evaluate(rule(null, "0800-1800", null, null, null)).passed());
        assertFalse(after.evaluate(rule(null, "0800-1800", null, null, null)).passed());
    }

    @Test
    void invertedTimeFrameAlwaysFailsWithWarning() {
        // start > end: legacy semantics forbid midnight wrap, so the rule must
        // reject every time of day and surface a warning.
        for (LocalTime t : new LocalTime[]{
                LocalTime.of(0, 0),
                LocalTime.of(12, 0),
                LocalTime.of(22, 0),
                LocalTime.of(23, 59)
        }) {
            RuleEvaluator ev = evaluatorAt(LocalDateTime.of(LocalDate.of(2026, 6, 15), t));

            RuleEvaluator.Result r = ev.evaluate(rule(null, "2200-0600", null, null, null));

            assertFalse(r.passed(), "expected fail at " + t);
            assertFalse(r.warnings().isEmpty(), "expected warning at " + t);
        }
    }

    @Test
    void timeFrameMalformedFails() {
        RuleEvaluator ev = evaluatorAt("2026-06-15T12:00:00");

        RuleEvaluator.Result r = ev.evaluate(rule(null, "1200", null, null, null));

        assertFalse(r.passed());
        assertFalse(r.warnings().isEmpty());
    }

    @Test
    void weekdayMatchesCaseInsensitivelyAndTrimsWhitespace() {
        // 2026-12-01 is a Tuesday.
        RuleEvaluator ev = evaluatorAt("2026-12-01T10:00:00");

        assertTrue(ev.evaluate(rule(null, null, "MO, TU , we", null, null)).passed());
    }

    @Test
    void weekdayWithoutTodayFails() {
        // Tuesday
        RuleEvaluator ev = evaluatorAt("2026-12-01T10:00:00");

        assertFalse(ev.evaluate(rule(null, null, "mo,we,fr", null, null)).passed());
    }

    @Test
    void weekdayUnknownTokenEmitsWarningButDoesNotBlockMatch() {
        // Put the bad token first so it is actually inspected before "tu" matches.
        RuleEvaluator ev = evaluatorAt("2026-12-01T10:00:00"); // Tuesday

        RuleEvaluator.Result r = ev.evaluate(rule(null, null, "foo,tu", null, null));

        assertTrue(r.passed());
        assertFalse(r.warnings().isEmpty());
    }

    @Test
    void weekNumberEvenWeeks() {
        // 2026-01-05 → ISO week 2 → (2 + 0) % 2 == 0 → grant.
        RuleEvaluator ev = evaluatorAt("2026-01-05T10:00:00");

        assertTrue(ev.evaluate(rule(null, null, null, 2, 0)).passed());
    }

    @Test
    void weekNumberOddWeeks() {
        // 2026-01-05 → ISO week 2; divisor 2 offset 1 → (2 + 1) % 2 == 1 → deny.
        RuleEvaluator ev = evaluatorAt("2026-01-05T10:00:00");

        assertFalse(ev.evaluate(rule(null, null, null, 2, 1)).passed());

        // 2026-01-12 → ISO week 3; (3 + 1) % 2 == 0 → grant.
        RuleEvaluator onOddWeek = evaluatorAt("2026-01-12T10:00:00");

        assertTrue(onOddWeek.evaluate(rule(null, null, null, 2, 1)).passed());
    }

    @Test
    void weekNumberOffsetDefaultsToZero() {
        // Explicitly check null offset path.
        RuleEvaluator ev = evaluatorAt("2026-01-05T10:00:00"); // ISO week 2

        assertTrue(ev.evaluate(rule(null, null, null, 2, null)).passed());
    }

    @Test
    void weekNumberHandlesIsoWeekBasedYearRollover() {
        // 2024-12-30 and 2024-12-31 are Mon/Tue of ISO week 1 of 2025
        // (week-based-year differs from calendar year).
        RuleEvaluator ev = evaluatorAt("2024-12-30T10:00:00");
        int isoWeek = ZonedDateTime.of(LocalDateTime.of(2024, 12, 30, 10, 0), UTC)
                .get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR);

        // Sanity: this date is week 1, so parity (1 + 0) % 2 = 1, divisor=2 must deny.
        assertFalse(ev.evaluate(rule(null, null, null, 2, 0)).passed());
        // And the week number we used is indeed 1, proving we didn't accidentally
        // read the calendar year's week number (52).
        assertTrue(isoWeek == 1);
    }

    @Test
    void weekNumberDivisorZeroOrNegativeFails() {
        RuleEvaluator ev = evaluatorAt("2026-06-15T10:00:00");

        RuleEvaluator.Result zero = ev.evaluate(rule(null, null, null, 0, 0));
        RuleEvaluator.Result neg = ev.evaluate(rule(null, null, null, -3, 0));

        assertFalse(zero.passed());
        assertFalse(zero.warnings().isEmpty());
        assertFalse(neg.passed());
        assertFalse(neg.warnings().isEmpty());
    }

    @Test
    void allSetAttributesMustPassTogether() {
        // Friday, 2026-06-19T10:00: in date frame, in time window, right weekday,
        // ISO week 25 → (25 + 0) % 5 == 0 → grant.
        RuleEvaluator ev = evaluatorAt("2026-06-19T10:00:00");
        Rule r = rule("20260101-20261231", "0800-1800", "mo,tu,we,th,fr", 5, 0);

        assertTrue(ev.evaluate(r).passed());
    }

    @Test
    void onlyOneUnsetAttributeStillShortCircuits() {
        // Same as above but outside the date frame → whole rule fails.
        RuleEvaluator ev = evaluatorAt("2027-06-19T10:00:00");
        Rule r = rule("20260101-20261231", "0800-1800", "mo,tu,we,th,fr", 5, 0);

        assertFalse(ev.evaluate(r).passed());
    }
}
