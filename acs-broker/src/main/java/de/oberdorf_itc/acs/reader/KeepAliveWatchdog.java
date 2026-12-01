package de.oberdorf_itc.acs.reader;

import de.oberdorf_itc.acs.model.StatusEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tracks the last keep-alive time per reader IP and emits
 * {@link StatusEvent}s on transitions (v3-design §7).
 *
 * <p>To avoid topic flooding (open item O7) only edge events are published:
 * the first keep-alive after a reader comes online emits nothing (the connect
 * event already covered it), subsequent keep-alives update state silently,
 * and the switch across the {@code FEIG_KEEPALIVE_TIMEOUT_SECONDS} threshold
 * emits exactly one {@code error}/{@code info} pair.</p>
 */
public final class KeepAliveWatchdog {

    private static final Logger logger = LoggerFactory.getLogger(KeepAliveWatchdog.class);

    private final Clock clock;
    private final Duration timeout;
    private final BiConsumer<String, StatusEvent> publisher;

    private final Map<String, Instant> lastSeen = new ConcurrentHashMap<>();
    private final Map<String, Boolean> timedOut = new ConcurrentHashMap<>();

    public KeepAliveWatchdog(Clock clock, Duration timeout,
                             BiConsumer<String, StatusEvent> publisher) {
        this.clock = clock;
        this.timeout = timeout;
        this.publisher = publisher;
    }

    /** Record a keep-alive for the given reader IP. Emits a restore event if
     *  the reader had previously timed out. */
    public void onKeepAlive(String readerIp) {
        Instant now = Instant.now(clock);
        lastSeen.put(readerIp, now);
        Boolean wasTimedOut = timedOut.put(readerIp, Boolean.FALSE);
        if (Boolean.TRUE.equals(wasTimedOut)) {
            publisher.accept(readerIp, event(StatusEvent.SEVERITY_INFO,
                    "keepalive-restored", "reader " + readerIp + " keep-alive resumed"));
        }
    }

    /** Start tracking a reader when it connects. */
    public void onConnect(String readerIp) {
        lastSeen.put(readerIp, Instant.now(clock));
        timedOut.putIfAbsent(readerIp, Boolean.FALSE);
    }

    /** Stop tracking a reader when it disconnects. */
    public void onDisconnect(String readerIp) {
        lastSeen.remove(readerIp);
        timedOut.remove(readerIp);
    }

    /**
     * Runs the watchdog check. Intended to be scheduled by the caller; each
     * reader whose last keep-alive is older than {@link #timeout} causes
     * exactly one {@code error} StatusEvent while in the timed-out state.
     */
    public void tick() {
        Instant now = Instant.now(clock);
        for (Map.Entry<String, Instant> e : lastSeen.entrySet()) {
            String ip = e.getKey();
            Instant last = e.getValue();
            boolean currentlyTimedOut = Boolean.TRUE.equals(timedOut.get(ip));
            boolean overdue = Duration.between(last, now).compareTo(timeout) > 0;
            if (overdue && !currentlyTimedOut) {
                timedOut.put(ip, Boolean.TRUE);
                publisher.accept(ip, event(StatusEvent.SEVERITY_ERROR,
                        "keepalive-timeout",
                        "no keep-alive from reader " + ip + " for " + timeout.toSeconds() + "s"));
                logger.warn("Reader {} keep-alive timeout ({}s)", ip, timeout.toSeconds());
            }
        }
    }

    private StatusEvent event(String severity, String status, String description) {
        String ts = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
        return new StatusEvent(ts, severity, status, description);
    }
}
