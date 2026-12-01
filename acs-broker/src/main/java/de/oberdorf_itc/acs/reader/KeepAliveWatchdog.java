package de.oberdorf_itc.acs.reader;

import de.oberdorf_itc.acs.model.StatusEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tracks the last keep-alive time per reader IP and emits
 * {@link StatusEvent}s on edges plus a rate-limited heartbeat summary
 * (v3-design §7 + open item O7).
 *
 * <p>The FEIG CPR50.10 opens a fresh TCP connection for every keep-alive, so
 * raw connect/disconnect events would flood the MQTT bus. The watchdog
 * therefore:</p>
 * <ul>
 *   <li>treats disconnects as routine — monitoring continues across them;</li>
 *   <li>emits a single {@code info reader-heartbeat} event per reader every
 *       {@code FEIG_KEEPALIVE_SUMMARY_INTERVAL_SECONDS} with the number of
 *       keep-alives received since the last report;</li>
 *   <li>still emits {@code error keepalive-timeout} on the first tick where a
 *       reader has been silent longer than the configured threshold, and
 *       {@code info keepalive-restored} when the stream resumes.</li>
 * </ul>
 */
public final class KeepAliveWatchdog {

    private static final Logger logger = LoggerFactory.getLogger(KeepAliveWatchdog.class);

    private final Clock clock;
    private final Duration timeout;
    private final Duration summaryInterval;
    private final BiConsumer<String, StatusEvent> publisher;

    private final Map<String, Instant> lastSeen = new ConcurrentHashMap<>();
    private final Map<String, Boolean> timedOut = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastSummaryAt = new ConcurrentHashMap<>();

    public KeepAliveWatchdog(Clock clock,
                             Duration timeout,
                             Duration summaryInterval,
                             BiConsumer<String, StatusEvent> publisher) {
        this.clock = clock;
        this.timeout = timeout;
        this.summaryInterval = summaryInterval;
        this.publisher = publisher;
    }

    /** Counts a keep-alive from the reader. Emits a restore event if the
     *  reader had previously been in the timed-out state. */
    public void onKeepAlive(String readerIp) {
        Instant now = Instant.now(clock);
        Instant previous = lastSeen.put(readerIp, now);
        long count = counters.computeIfAbsent(readerIp, k -> new AtomicLong()).incrementAndGet();
        lastSummaryAt.putIfAbsent(readerIp, now);
        logger.debug("Keep-alive from {} (#{} since last summary, {}s since previous)", readerIp, count,
                previous == null ? "-" : Duration.between(previous, now).toSeconds());
        Boolean wasTimedOut = timedOut.put(readerIp, Boolean.FALSE);
        if (Boolean.TRUE.equals(wasTimedOut)) {
            logger.info("Reader {} keep-alive restored", readerIp);
            publisher.accept(readerIp, event(StatusEvent.SEVERITY_INFO,
                    "keepalive-restored", "reader " + readerIp + " keep-alive resumed"));
        }
    }

    /** Registers a reader. Idempotent; safe to call on every TCP connect. */
    public void onConnect(String readerIp) {
        Instant now = Instant.now(clock);
        if (lastSeen.putIfAbsent(readerIp, now) == null) {
            logger.debug("Watchdog now monitoring reader {}", readerIp);
        }
        timedOut.putIfAbsent(readerIp, Boolean.FALSE);
        lastSummaryAt.putIfAbsent(readerIp, now);
    }

    /**
     * Routine TCP disconnect — no-op. The CPR50 cycles the TCP socket per
     * keep-alive; wiping tracking state on every disconnect would lose the
     * {@link #timedOut} flag and the heartbeat counter, so we rely on
     * {@link #tick()} to detect real reader loss via the timeout threshold.
     */
    public void onDisconnect(String readerIp) {
        // intentionally empty
    }

    /** Runs the watchdog check and the heartbeat summary. Intended to be
     *  scheduled by the caller. */
    public void tick() {
        Instant now = Instant.now(clock);
        for (Map.Entry<String, Instant> e : lastSeen.entrySet()) {
            String ip = e.getKey();
            Instant last = e.getValue();
            boolean currentlyTimedOut = Boolean.TRUE.equals(timedOut.get(ip));
            Duration silence = Duration.between(last, now);
            boolean overdue = silence.compareTo(timeout) > 0;
            logger.trace("Watchdog tick: reader {} silent for {}s (timeout {}s, timedOut={})",
                    ip, silence.toSeconds(), timeout.toSeconds(), currentlyTimedOut);
            if (overdue && !currentlyTimedOut) {
                timedOut.put(ip, Boolean.TRUE);
                publisher.accept(ip, event(StatusEvent.SEVERITY_ERROR,
                        "keepalive-timeout",
                        "no keep-alive from reader " + ip + " for " + timeout.toSeconds() + "s"));
                logger.warn("Reader {} keep-alive timeout ({}s)", ip, timeout.toSeconds());
            }
            maybeEmitSummary(ip, now);
        }
    }

    private void maybeEmitSummary(String ip, Instant now) {
        Instant lastReport = lastSummaryAt.get(ip);
        if (lastReport == null) {
            lastSummaryAt.put(ip, now);
            return;
        }
        if (Duration.between(lastReport, now).compareTo(summaryInterval) < 0) {
            return;
        }
        AtomicLong counter = counters.get(ip);
        long count = counter == null ? 0L : counter.getAndSet(0L);
        lastSummaryAt.put(ip, now);
        if (count <= 0L) {
            return;
        }
        long seconds = Duration.between(lastReport, now).toSeconds();
        logger.debug("Reader {} heartbeat summary: {} keep-alive(s) in {}s", ip, count, seconds);
        publisher.accept(ip, event(StatusEvent.SEVERITY_INFO,
                "reader-heartbeat",
                "reader " + ip + " sent " + count + " keep-alive"
                        + (count == 1L ? "" : "s") + " in the last " + seconds + "s"));
    }

    private StatusEvent event(String severity, String status, String description) {
        String ts = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
        return new StatusEvent(ts, severity, status, description);
    }
}
