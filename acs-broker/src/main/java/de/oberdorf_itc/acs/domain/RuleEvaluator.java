package de.oberdorf_itc.acs.domain;

import de.oberdorf_itc.acs.ldap.model.Rule;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Evaluates an {@link Rule} against the current time (v3-design §6 rule
 * evaluation).
 *
 * <p>Rules fail closed: unset attributes mean "no limitation" for that
 * dimension, but any <em>unparsable</em> value causes the rule to fail and
 * emits a warning for the StatusEvent stream.</p>
 *
 * <p>Thread-safe once constructed (the {@link Clock} is used read-only).</p>
 */
public final class RuleEvaluator {

    private static final Logger logger = LoggerFactory.getLogger(RuleEvaluator.class);

    private static final Map<String, DayOfWeek> WEEKDAYS = Map.of(
            "mo", DayOfWeek.MONDAY,
            "tu", DayOfWeek.TUESDAY,
            "we", DayOfWeek.WEDNESDAY,
            "th", DayOfWeek.THURSDAY,
            "fr", DayOfWeek.FRIDAY,
            "sa", DayOfWeek.SATURDAY,
            "su", DayOfWeek.SUNDAY);

    private final Clock clock;

    public RuleEvaluator(Clock clock) {
        this.clock = clock;
    }

    public Result evaluate(Rule rule) {
        ZonedDateTime now = ZonedDateTime.now(clock);
        List<String> warnings = new ArrayList<>();
        boolean passed = true;

        logger.trace("Evaluating rule '{}' at {}", rule.cn(), now);

        if (rule.dateFrame() != null) {
            boolean ok = checkDateFrame(rule.dateFrame(), now.toLocalDate(), warnings, rule.cn());
            logger.trace("rule '{}': dateFrame {} vs {} -> {}", rule.cn(), rule.dateFrame(), now.toLocalDate(), ok);
            if (!ok) {
                passed = false;
            }
        }
        if (rule.timeFrame() != null) {
            boolean ok = checkTimeFrame(rule.timeFrame(), now.toLocalTime(), warnings, rule.cn());
            logger.trace("rule '{}': timeFrame {} vs {} -> {}", rule.cn(), rule.timeFrame(), now.toLocalTime(), ok);
            if (!ok) {
                passed = false;
            }
        }
        if (rule.weekday() != null) {
            boolean ok = checkWeekday(rule.weekday(), now.getDayOfWeek(), warnings, rule.cn());
            logger.trace("rule '{}': weekday {} vs {} -> {}", rule.cn(), rule.weekday(), now.getDayOfWeek(), ok);
            if (!ok) {
                passed = false;
            }
        }
        if (rule.weekNumberDivisor() != null) {
            int offset = rule.weekNumberOffset() == null ? 0 : rule.weekNumberOffset();
            boolean ok = checkWeekNumber(rule.weekNumberDivisor(), offset, now, warnings, rule.cn());
            logger.trace("rule '{}': ISO week {} (+{}) % {} == 0 -> {}", rule.cn(),
                    now.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), offset, rule.weekNumberDivisor(), ok);
            if (!ok) {
                passed = false;
            }
        }
        logger.trace("rule '{}' result: passed={}, warnings={}", rule.cn(), passed, warnings);
        return new Result(passed, warnings);
    }

    private static boolean checkDateFrame(String value, LocalDate today, List<String> warnings, String ruleCn) {
        String[] parts = value.split("-", -1);
        if (parts.length != 2) {
            warnings.add("rule '" + ruleCn + "': dateFrame malformed: " + value);
            return false;
        }
        try {
            LocalDate from = LocalDate.parse(parts[0], IsoWeek.YYYYMMDD);
            LocalDate to = LocalDate.parse(parts[1], IsoWeek.YYYYMMDD);
            return !today.isBefore(from) && !today.isAfter(to);
        } catch (DateTimeParseException e) {
            warnings.add("rule '" + ruleCn + "': dateFrame unparsable: " + value);
            return false;
        }
    }

    private static boolean checkTimeFrame(String value, LocalTime now, List<String> warnings, String ruleCn) {
        String[] parts = value.split("-", -1);
        if (parts.length != 2) {
            warnings.add("rule '" + ruleCn + "': timeFrame malformed: " + value);
            return false;
        }
        LocalTime from;
        LocalTime to;
        try {
            from = parseHHmm(parts[0]);
            to = parseHHmm(parts[1]);
        } catch (DateTimeParseException e) {
            warnings.add("rule '" + ruleCn + "': timeFrame unparsable: " + value);
            return false;
        }
        if (from.isAfter(to)) {
            // Legacy behaviour: no wrap over midnight. Inverted frames always fail.
            warnings.add("rule '" + ruleCn + "': timeFrame start > end (no midnight wrap): " + value);
            return false;
        }
        return !now.isBefore(from) && !now.isAfter(to);
    }

    private static boolean checkWeekday(String value, DayOfWeek today, List<String> warnings, String ruleCn) {
        for (String token : value.split(",", -1)) {
            String trimmed = token.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty()) continue;
            DayOfWeek d = WEEKDAYS.get(trimmed);
            if (d == null) {
                warnings.add("rule '" + ruleCn + "': weekday token '" + trimmed + "' unrecognised");
                continue;
            }
            if (d == today) {
                return true;
            }
        }
        return false;
    }

    private static boolean checkWeekNumber(int divisor, int offset, ZonedDateTime now,
                                           List<String> warnings, String ruleCn) {
        if (divisor <= 0) {
            warnings.add("rule '" + ruleCn + "': weekNumberDivisor must be > 0 (was " + divisor + ")");
            return false;
        }
        int isoWeek = now.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
        return ((isoWeek + offset) % divisor) == 0;
    }

    private static LocalTime parseHHmm(String s) {
        if (s == null || s.length() != 4) {
            throw new DateTimeParseException("Not HHmm", s == null ? "" : s, 0);
        }
        int hour = Integer.parseInt(s.substring(0, 2));
        int minute = Integer.parseInt(s.substring(2, 4));
        return LocalTime.of(hour, minute);
    }

    /** Outcome of evaluating a single rule. */
    public record Result(boolean passed, List<String> warnings) {
        public Result {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    private static final class IsoWeek {
        static final java.time.format.DateTimeFormatter YYYYMMDD =
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd");

        private IsoWeek() {}
    }
}
