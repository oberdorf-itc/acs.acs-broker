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

    private static final class Collect implements java.util.function.BiConsumer<String, StatusEvent> {
        final List<String> reports = new ArrayList<>();
        @Override public void accept(String ip, StatusEvent e) {
            reports.add(ip + ":" + e.severity() + ":" + e.status());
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

    @Test
    void firstTimeoutEmitsErrorEventOnce() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();
        w.tick(); // still overdue, must not re-fire

        assertEquals(1, c.reports.size());
        assertEquals(IP + ":error:keepalive-timeout", c.reports.get(0));
    }

    @Test
    void keepAliveRestoresAfterTimeout() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();
        clock.advance(Duration.ofSeconds(5));
        w.onKeepAlive(IP);

        assertEquals(List.of(
                IP + ":error:keepalive-timeout",
                IP + ":info:keepalive-restored"
        ), c.reports);
    }

    @Test
    void keepAliveWithinWindowDoesNotEmit() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect(IP);
        for (int i = 0; i < 5; i++) {
            clock.advance(Duration.ofSeconds(10));
            w.onKeepAlive(IP);
            w.tick();
        }

        assertTrue(c.reports.isEmpty());
    }

    @Test
    void disconnectStopsTracking() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect(IP);
        w.onDisconnect(IP);
        clock.advance(Duration.ofHours(1));
        w.tick();

        assertTrue(c.reports.isEmpty());
    }

    @Test
    void secondTimeoutAfterRestoreFiresNewError() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect(IP);
        clock.advance(Duration.ofSeconds(90));
        w.tick();                                 // error
        clock.advance(Duration.ofSeconds(5));
        w.onKeepAlive(IP);                        // restored
        clock.advance(Duration.ofSeconds(90));
        w.tick();                                 // error again

        assertEquals(3, c.reports.size());
        assertEquals(IP + ":error:keepalive-timeout", c.reports.get(0));
        assertEquals(IP + ":info:keepalive-restored", c.reports.get(1));
        assertEquals(IP + ":error:keepalive-timeout", c.reports.get(2));
    }

    @Test
    void tracksMultipleReadersIndependently() {
        StepClock clock = new StepClock(Instant.parse("2026-12-01T10:00:00Z"));
        Collect c = new Collect();
        KeepAliveWatchdog w = new KeepAliveWatchdog(clock, Duration.ofSeconds(60), c);

        w.onConnect("10.1.1.10");
        w.onConnect("10.1.1.11");
        clock.advance(Duration.ofSeconds(30));
        w.onKeepAlive("10.1.1.11");
        clock.advance(Duration.ofSeconds(40)); // .10 last seen 70s ago, .11 last seen 40s ago
        w.tick();

        assertEquals(1, c.reports.size());
        assertEquals("10.1.1.10:error:keepalive-timeout", c.reports.get(0));
    }
}
