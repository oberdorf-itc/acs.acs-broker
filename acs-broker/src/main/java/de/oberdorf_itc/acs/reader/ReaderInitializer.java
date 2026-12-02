package de.oberdorf_itc.acs.reader;

import de.oberdorf_itc.acs.config.ReaderInitConfig;
import de.oberdorf_itc.acs.ldap.model.ReaderEndpoint;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.StatusEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Host-mode initialization of the readers assigned to this broker, run once
 * at startup before the notification listener (v3-design D13).
 *
 * <p>For every entry point with {@code oitcACSBrokerID = ACS_BROKER_ID}:</p>
 * <ol>
 *   <li>validate the entry (exactly one IPv4 {@code ipHostNumber}, port,
 *       {@code oitcACSReaderCommunicationEncrypted = FALSE});</li>
 *   <li>run {@link ReaderHostClient#initialize} ([0x66] reader info and,
 *       unless disabled, [0x63] CPU reset).</li>
 * </ol>
 *
 * <p>Readers are handled in parallel with an overall deadline per reader.
 * Nothing here stops the broker: skipped or failed readers are logged,
 * counted in {@code reader_host_init} and reported as MQTT status
 * {@code warning}.</p>
 */
public final class ReaderInitializer {

    private static final Logger logger = LoggerFactory.getLogger(ReaderInitializer.class);

    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final int MAX_PARALLEL = 4;

    static final String RESULT_OK = "ok";
    static final String RESULT_FAILED = "failed";
    static final String RESULT_SKIPPED = "skipped";
    static final String NO_IP_LABEL = "invalid";

    private final ReaderInitConfig config;
    private final Function<String, List<ReaderEndpoint>> endpointLookup;
    private final ReaderHostClient client;
    private final BrokerMetrics metrics;
    private final BiConsumer<String, StatusEvent> statusPublisher;
    private final Clock clock;

    /**
     * @param endpointLookup  broker ID → assigned entry points (normally
     *                        {@code LdapService::findReaderEndpointsForBroker})
     * @param statusPublisher (reader IP, event) → MQTT status
     */
    public ReaderInitializer(ReaderInitConfig config,
                             Function<String, List<ReaderEndpoint>> endpointLookup,
                             ReaderHostClient client,
                             BrokerMetrics metrics,
                             BiConsumer<String, StatusEvent> statusPublisher,
                             Clock clock) {
        this.config = config;
        this.endpointLookup = endpointLookup;
        this.client = client;
        this.metrics = metrics;
        this.statusPublisher = statusPublisher;
        this.clock = clock;
    }

    /** Counts per result, for the log and tests. */
    public record Summary(int ok, int failed, int skipped) {
        static final Summary NONE = new Summary(0, 0, 0);
    }

    /** A validated host-mode target. */
    record Target(String cn, String ip, int port) {}

    public Summary run() {
        if (!config.enabled()) {
            logger.info("ACS_BROKER_ID not set: skipping reader host-mode initialization");
            return Summary.NONE;
        }

        List<ReaderEndpoint> endpoints;
        try {
            endpoints = endpointLookup.apply(config.brokerId());
        } catch (RuntimeException e) {
            logger.error("Reader host-mode initialization skipped: LDAP lookup of entry points "
                    + "for broker ID {} failed: {}", config.brokerId(), e.getMessage());
            return Summary.NONE;
        }
        if (endpoints.isEmpty()) {
            logger.warn("No entry points with oitcACSBrokerID={} found: no reader to initialize",
                    config.brokerId());
            return Summary.NONE;
        }
        logger.info("Reader host-mode initialization for broker ID {}: {} entry point(s), CPU reset {}",
                config.brokerId(), endpoints.size(), config.cpuReset() ? "on" : "off");

        int skipped = 0;
        List<Target> targets = new ArrayList<>();
        for (ReaderEndpoint ep : endpoints) {
            Target t = validate(ep);
            if (t == null) {
                skipped++;
            } else {
                targets.add(t);
            }
        }

        int ok = 0;
        int failed = 0;
        if (!targets.isEmpty()) {
            Map<Target, Boolean> results = initializeAll(targets);
            for (boolean success : results.values()) {
                if (success) ok++; else failed++;
            }
        }

        Summary summary = new Summary(ok, failed, skipped);
        logger.info("Reader host-mode initialization done: {} ok, {} failed, {} skipped",
                summary.ok(), summary.failed(), summary.skipped());
        return summary;
    }

    /** @return the target, or {@code null} if the entry has to be skipped (already logged). */
    Target validate(ReaderEndpoint ep) {
        List<String> ips = ep.ipHostNumbers().stream().filter(ip -> IPV4.matcher(ip).matches()).toList();
        if (ips.size() != 1 || ep.ipHostNumbers().size() != 1) {
            logger.warn("Entry point {}: need exactly one IPv4 ipHostNumber, found {} value(s) — skipped",
                    ep.dn(), ep.ipHostNumbers().size());
            metrics.readerHostInit().labelValues(NO_IP_LABEL, RESULT_SKIPPED).inc();
            return null;
        }
        String ip = ips.get(0);

        if (!Boolean.FALSE.equals(ep.communicationEncrypted())) {
            String reason = ep.communicationEncrypted() == null
                    ? "oitcACSReaderCommunicationEncrypted is not set"
                    : "encrypted reader communication is not supported by the FEIG SDK";
            skip(ep, ip, reason);
            return null;
        }

        int port = ep.hostModePort() != null ? ep.hostModePort() : ReaderEndpoint.DEFAULT_HOST_MODE_PORT;
        if (port < 1 || port > 65535) {
            skip(ep, ip, "oitcACSReaderHostModeTCPPort " + port + " is out of range");
            return null;
        }
        return new Target(ep.cn(), ip, port);
    }

    private void skip(ReaderEndpoint ep, String ip, String reason) {
        logger.warn("Reader {} ({}): host-mode initialization skipped: {}", ep.cn(), ip, reason);
        metrics.readerHostInit().labelValues(ip, RESULT_SKIPPED).inc();
        publish(ip, status(StatusEvent.SEVERITY_WARNING, "reader-init-skipped",
                "host-mode initialization skipped: " + reason));
    }

    private Map<Target, Boolean> initializeAll(List<Target> targets) {
        Duration timeout = Duration.ofSeconds(config.timeoutSeconds());
        // connect + [0x66] + [0x63] + disconnect, each bounded by the SDK timeout.
        long deadlineMs = timeout.toMillis() * 4 + 1000;

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(MAX_PARALLEL, targets.size()), daemon());
        Map<Target, Future<String>> futures = new LinkedHashMap<>();
        for (Target t : targets) {
            futures.put(t, pool.submit(() -> client.initialize(t.ip(), t.port(), config.cpuReset(), timeout)));
        }
        pool.shutdown();

        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        Map<Target, Boolean> results = new LinkedHashMap<>();
        for (Map.Entry<Target, Future<String>> e : futures.entrySet()) {
            Target t = e.getKey();
            try {
                long waitNs = Math.max(0, until - System.nanoTime());
                String description = e.getValue().get(waitNs, TimeUnit.NANOSECONDS);
                succeeded(t, description);
                results.put(t, true);
            } catch (TimeoutException ex) {
                e.getValue().cancel(true);
                failed(t, "no result within " + deadlineMs + " ms");
                results.put(t, false);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                failed(t, cause instanceof ReaderHostClient.ReaderHostException
                        ? cause.getMessage()
                        : cause.getClass().getSimpleName() + ": " + cause.getMessage());
                results.put(t, false);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                failed(t, "interrupted");
                results.put(t, false);
            }
        }
        pool.shutdownNow();
        return results;
    }

    private void succeeded(Target t, String description) {
        String action = config.cpuReset() ? "reader info read, CPU reset sent" : "reader info read";
        logger.info("Reader {} ({}:{}): {} — {}", t.cn(), t.ip(), t.port(), action, description);
        metrics.readerHostInit().labelValues(t.ip(), RESULT_OK).inc();
        publish(t.ip(), status(StatusEvent.SEVERITY_INFO,
                config.cpuReset() ? "reader-reset" : "reader-info",
                "host-mode initialization: " + action + " (" + description + ")"));
    }

    private void failed(Target t, String reason) {
        logger.warn("Reader {} ({}:{}): host-mode initialization failed: {}", t.cn(), t.ip(), t.port(), reason);
        metrics.readerHostInit().labelValues(t.ip(), RESULT_FAILED).inc();
        publish(t.ip(), status(StatusEvent.SEVERITY_WARNING, "reader-init-failed",
                "host-mode initialization failed: " + reason));
    }

    private void publish(String ip, StatusEvent event) {
        try {
            statusPublisher.accept(ip, event);
        } catch (RuntimeException e) {
            logger.warn("Failed to publish status '{}' for {}: {}", event.status(), ip, e.getMessage());
        }
    }

    private StatusEvent status(String severity, String status, String description) {
        String ts = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
        return new StatusEvent(ts, severity, status, description);
    }

    private static java.util.concurrent.ThreadFactory daemon() {
        AtomicInteger counter = new AtomicInteger();
        return r -> {
            Thread th = new Thread(r, "acs-reader-init-" + counter.incrementAndGet());
            th.setDaemon(true);
            return th;
        };
    }
}
