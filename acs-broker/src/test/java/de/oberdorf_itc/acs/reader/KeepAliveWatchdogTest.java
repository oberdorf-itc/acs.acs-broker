package de.oberdorf_itc.acs.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.oberdorf_itc.acs.model.StatusEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeepAliveWatchdogTest {

    private static final String IP = "10.1.1.10";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    /** A summary interval long enough that the legacy timeout/restore tests never cross it. */
    private static final Duration SUMMARY_NEVER = Duration.ofHours(1);

    private static final class Collect implements java.util.function.BiConsumer<String, StatusEvent> {
        final List<String> reports = new ArrayList<>();
        @Override public void accept(String ip, StatusEvent e) {
            reports.add(ip + ":" + e.severity() + ":" + e.status() + ":" + e.description());
        }
    }

    private static final class StepClock extends Clock {
        private Instant now;
        StepClock(Instant start) { this.now = start; }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    private KeepAliveWatchdog build(StepClock clock, Duration timeout, Duration summary, Collect c) {
        return new KeepAliveWatchdog(clock, timeout, summary, c);
    }

    @Test
    void firstTimeoutEmitsErrorEventOnce() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();
        w.tick(); // still overdue, must not re-fire

        assertEquals(1, c.reports.size());
        assertTrue(c.reports.get(0).startsWith(IP + ":error:keepalive-timeout"));
    }

    @Test
    void keepAliveRestoresAfterTimeout() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();
        clock.advance(Duration.ofSeconds(5));
        w.onKeepAlive(IP);

        assertEquals(2, c.reports.size());
        assertTrue(c.reports.get(0).startsWith(IP + ":error:keepalive-timeout"));
        assertTrue(c.reports.get(1).startsWith(IP + ":info:keepalive-restored"));
    }

    @Test
    void keepAliveWithinWindowDoesNotEmit() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect(IP);
        for (int i = 0; i < 5; i++) {
            clock.advance(Duration.ofSeconds(10));
            w.onKeepAlive(IP);
            w.tick();
        }

        assertTrue(c.reports.isEmpty());
    }

    @Test
    void disconnectIsRoutineAndDoesNotStopMonitoring() {
        // The CPR50 cycles the TCP connection for every keep-alive, so a
        // disconnect must not wipe the watchdog state — otherwise the reader
        // could silently drop off the net without any error event.
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect(IP);
        w.onDisconnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();

        assertEquals(1, c.reports.size());
        assertTrue(c.reports.get(0).startsWith(IP + ":error:keepalive-timeout"));
    }

    @Test
    void secondTimeoutAfterRestoreFiresNewError() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();
        clock.advance(Duration.ofSeconds(5));
        w.onKeepAlive(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();

        assertEquals(3, c.reports.size());
        assertTrue(c.reports.get(0).startsWith(IP + ":error:keepalive-timeout"));
        assertTrue(c.reports.get(1).startsWith(IP + ":info:keepalive-restored"));
        assertTrue(c.reports.get(2).startsWith(IP + ":error:keepalive-timeout"));
    }

    @Test
    void tracksMultipleReadersIndependently() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, DEFAULT_TIMEOUT, SUMMARY_NEVER, c);

        w.onConnect("10.1.1.10");
        w.onConnect("10.1.1.11");
        clock.advance(Duration.ofSeconds(30));
        w.onKeepAlive("10.1.1.11");
        clock.advance(Duration.ofSeconds(40)); // .10 last seen 70s ago, .11 last seen 40s ago
        w.tick();

        assertEquals(1, c.reports.size());
        assertTrue(c.reports.get(0).startsWith("10.1.1.10:error:keepalive-timeout"));
    }

    // ---- heartbeat summary ------------------------------------------------

    @Test
    void heartbeatSummaryEmitsCountAfterIntervalElapsed() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, Duration.ofSeconds(60), Duration.ofSeconds(60), c);

        w.onConnect(IP);
        for (int i = 0; i < 12; i++) {
            clock.advance(Duration.ofSeconds(5));
            w.onKeepAlive(IP);
        }
        // 60s elapsed, 12 keepalives counted
        w.tick();

        assertEquals(1, c.reports.size());
        String r = c.reports.get(0);
        assertTrue(r.startsWith(IP + ":info:reader-heartbeat"), r);
        assertTrue(r.contains("12 keep-alives"), r);
    }

    @Test
    void heartbeatSummaryResetsCounterBetweenReports() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, Duration.ofSeconds(120), Duration.ofSeconds(60), c);

        w.onConnect(IP);
        // first window: 6 keepalives
        for (int i = 0; i < 6; i++) {
            clock.advance(Duration.ofSeconds(10));
            w.onKeepAlive(IP);
        }
        w.tick();
        // second window: 3 keepalives
        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofSeconds(20));
            w.onKeepAlive(IP);
        }
        w.tick();

        assertEquals(2, c.reports.size());
        assertTrue(c.reports.get(0).contains("6 keep-alives"), c.reports.get(0));
        assertTrue(c.reports.get(1).contains("3 keep-alives"), c.reports.get(1));
    }

    @Test
    void heartbeatSuppressedWhenNoKeepalivesArrived() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = build(clock, Duration.ofSeconds(600), Duration.ofSeconds(60), c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(120));
        w.tick();

        assertTrue(c.reports.isEmpty(), "no keepalives → no heartbeat summary");
    }
}
