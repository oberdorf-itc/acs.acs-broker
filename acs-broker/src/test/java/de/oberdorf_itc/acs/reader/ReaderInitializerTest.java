package de.oberdorf_itc.acs.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.oberdorf_itc.acs.config.ReaderInitConfig;
import de.oberdorf_itc.acs.ldap.LdapException;
import de.oberdorf_itc.acs.ldap.model.ReaderEndpoint;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReaderInitializerTest {

    private static final String BROKER = "broker-a";

    private BrokerMetrics metrics;
    private List<String> statuses;
    private Map<String, String> calls;
    private Clock clock;

    @BeforeEach
    void setUp() {
        metrics = new BrokerMetrics(new PrometheusRegistry());
        statuses = Collections.synchronizedList(new ArrayList<>());
        calls = new ConcurrentHashMap<>();
        clock = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneId.of("UTC"));
    }

    private ReaderInitializer initializer(ReaderInitConfig cfg, List<ReaderEndpoint> endpoints,
                                          ReaderHostClient client) {
        return new ReaderInitializer(cfg, id -> endpoints, client, metrics,
                (ip, ev) -> statuses.add(ip + " " + ev.severity() + " " + ev.status()), clock);
    }

    private ReaderHostClient recordingClient() {
        return (ip, port, reset, timeout) -> {
            calls.put(ip, port + "/" + reset + "/" + timeout.toSeconds());
            return "ID CPR50, device ID 1D7FF575";
        };
    }

    private static ReaderEndpoint ep(String cn, List<String> ips, Integer port, Boolean encrypted) {
        return new ReaderEndpoint("cn=" + cn + ",ou=ep", cn, ips, port, encrypted);
    }

    private double count(String ip, String result) {
        return metrics.readerHostInit().labelValues(ip, result).get();
    }

    @Test
    void disabledWithoutBrokerId() {
        ReaderInitializer init = new ReaderInitializer(ReaderInitConfig.DISABLED,
                id -> { throw new AssertionError("no lookup expected"); },
                (ip, port, reset, timeout) -> { throw new AssertionError("no call expected"); },
                metrics, (ip, ev) -> {}, clock);

        assertEquals(new ReaderInitializer.Summary(0, 0, 0), init.run());
    }

    @Test
    void initializesUnencryptedReaderWithResetAndPort() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, true, 7);
        ReaderInitializer.Summary s = initializer(cfg,
                List.of(ep("r1", List.of("10.1.2.10"), 10011, false)), recordingClient()).run();

        assertEquals(new ReaderInitializer.Summary(1, 0, 0), s);
        assertEquals("10011/true/7", calls.get("10.1.2.10"));
        assertEquals(List.of("10.1.2.10 info reader-reset"), statuses);
        assertEquals(1.0, count("10.1.2.10", ReaderInitializer.RESULT_OK));
    }

    @Test
    void defaultPortAndResetDisabled() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, false, 5);
        initializer(cfg, List.of(ep("r1", List.of("10.1.2.11"), null, false)), recordingClient()).run();

        assertEquals("10001/false/5", calls.get("10.1.2.11"));
        assertEquals(List.of("10.1.2.11 info reader-info"), statuses);
    }

    @Test
    void skipsEncryptedAndUnsetEncryption() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, true, 5);
        ReaderInitializer.Summary s = initializer(cfg, List.of(
                ep("enc", List.of("10.1.2.12"), 10001, true),
                ep("unset", List.of("10.1.2.14"), 10001, null)), recordingClient()).run();

        assertEquals(new ReaderInitializer.Summary(0, 0, 2), s);
        assertTrue(calls.isEmpty());
        assertTrue(statuses.contains("10.1.2.12 warning reader-init-skipped"));
        assertTrue(statuses.contains("10.1.2.14 warning reader-init-skipped"));
        assertEquals(1.0, count("10.1.2.12", ReaderInitializer.RESULT_SKIPPED));
    }

    @Test
    void skipsInvalidAddressesAndPorts() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, true, 5);
        ReaderInitializer.Summary s = initializer(cfg, List.of(
                ep("none", List.of(), 10001, false),
                ep("two", List.of("10.1.2.20", "10.1.2.21"), 10001, false),
                ep("bad", List.of("10.1.2/24"), 10001, false),
                ep("port", List.of("10.1.2.22"), 70000, false)), recordingClient()).run();

        assertEquals(new ReaderInitializer.Summary(0, 0, 4), s);
        assertTrue(calls.isEmpty());
        assertEquals(3.0, count(ReaderInitializer.NO_IP_LABEL, ReaderInitializer.RESULT_SKIPPED));
        // Only the entry with a valid IP gets a status event; others have no topic.
        assertEquals(List.of("10.1.2.22 warning reader-init-skipped"), statuses);
    }

    @Test
    void clientFailureIsReportedAndOthersContinue() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, true, 5);
        ReaderHostClient client = (ip, port, reset, timeout) -> {
            if (ip.equals("10.1.2.30")) {
                throw new ReaderHostClient.ReaderHostException("connect failed: rc=-1 (timeout)");
            }
            return "ok";
        };
        ReaderInitializer.Summary s = initializer(cfg, List.of(
                ep("down", List.of("10.1.2.30"), 10001, false),
                ep("up", List.of("10.1.2.31"), 10001, false)), client).run();

        assertEquals(new ReaderInitializer.Summary(1, 1, 0), s);
        assertTrue(statuses.contains("10.1.2.30 warning reader-init-failed"));
        assertTrue(statuses.contains("10.1.2.31 info reader-reset"));
        assertEquals(1.0, count("10.1.2.30", ReaderInitializer.RESULT_FAILED));
    }

    @Test
    void hangingReaderHitsDeadline() {
        ReaderInitConfig cfg = new ReaderInitConfig(BROKER, true, 1);
        CountDownLatch never = new CountDownLatch(1);
        ReaderHostClient client = (ip, port, reset, timeout) -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "late";
        };
        long start = System.nanoTime();
        ReaderInitializer.Summary s = initializer(cfg,
                List.of(ep("hang", List.of("10.1.2.40"), 10001, false)), client).run();

        assertEquals(new ReaderInitializer.Summary(0, 1, 0), s);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10);
        assertEquals(List.of("10.1.2.40 warning reader-init-failed"), statuses);
    }

    @Test
    void ldapFailureDoesNotThrow() {
        ReaderInitializer init = new ReaderInitializer(new ReaderInitConfig(BROKER, true, 5),
                id -> { throw new LdapException("down"); },
                recordingClient(), metrics, (ip, ev) -> {}, clock);

        assertEquals(new ReaderInitializer.Summary(0, 0, 0), init.run());
    }

    @Test
    void statusPublishFailureDoesNotAbort() {
        ReaderInitializer init = new ReaderInitializer(new ReaderInitConfig(BROKER, true, 5),
                id -> List.of(ep("r1", List.of("10.1.2.10"), 10001, false)),
                recordingClient(), metrics,
                (ip, ev) -> { throw new IllegalStateException("mqtt down"); }, clock);

        assertEquals(new ReaderInitializer.Summary(1, 0, 0), init.run());
    }

    @Test
    void lookupUsesBrokerId() {
        List<String> asked = new ArrayList<>();
        new ReaderInitializer(new ReaderInitConfig(BROKER, true, 5),
                id -> { asked.add(id); return List.<ReaderEndpoint>of(); },
                recordingClient(), metrics, (ip, ev) -> {}, clock).run();

        assertEquals(List.of(BROKER), asked);
    }
}
