package de.oberdorf_itc.acs.reader;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.domain.AccessDecision;
import de.oberdorf_itc.acs.domain.AccessDecisionService;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;
import de.oberdorf_itc.acs.mqtt.MqttPublisher;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Receives reader events on a worker thread and turns them into MQTT traffic.
 *
 * <p>Responsibilities:</p>
 * <ul>
 *   <li>Normalise the raw UID ({@link UidNormaliser}, config-driven byte
 *       reversal).</li>
 *   <li>Call {@link AccessDecisionService#decide} with the reader IP, UID and
 *       card payload.</li>
 *   <li>Publish an {@link AccessEvent} for every transponder read (granted or
 *       denied — denied events are required by the Notify Service for the red
 *       LED, per v3-design §7).</li>
 *   <li>Publish every warning the decision pipeline collected as a
 *       {@link StatusEvent}.</li>
 *   <li>Increment the {@code acs_access_granted / denied} Prometheus
 *       counters.</li>
 *   <li>Report reader connect/disconnect/keep-alive — the actual
 *       timeout handling lives in {@link KeepAliveWatchdog}.</li>
 * </ul>
 */
public final class MessageHandler implements ReaderEventSink {

    private static final Logger logger = LoggerFactory.getLogger(MessageHandler.class);

    private final BrokerConfig config;
    private final AccessDecisionService decisionService;
    private final MqttPublisher publisher;
    private final BrokerMetrics metrics;
    private final KeepAliveWatchdog watchdog;
    private final Clock clock;

    public MessageHandler(BrokerConfig config,
                          AccessDecisionService decisionService,
                          MqttPublisher publisher,
                          BrokerMetrics metrics,
                          KeepAliveWatchdog watchdog,
                          Clock clock) {
        this.config = config;
        this.decisionService = decisionService;
        this.publisher = publisher;
        this.metrics = metrics;
        this.watchdog = watchdog;
        this.clock = clock;
    }

    @Override
    public void onConnect(String readerIp) {
        watchdog.onConnect(readerIp);
        safePublishStatus(readerIp, info("reader-connected", "reader " + readerIp + " connected"));
    }

    @Override
    public void onDisconnect(String readerIp) {
        watchdog.onDisconnect(readerIp);
        safePublishStatus(readerIp, info("reader-disconnected", "reader " + readerIp + " disconnected"));
    }

    @Override
    public void onKeepAlive(String readerIp) {
        watchdog.onKeepAlive(readerIp);
    }

    @Override
    public void onTransponder(String readerIp, String rawUid, byte[] cardData) {
        Optional<String> uidOpt = UidNormaliser.normalise(rawUid, config.feigUidReverseBytes());
        if (uidOpt.isEmpty()) {
            safePublishStatus(readerIp,
                    warn("invalid-uid", "reader " + readerIp + " delivered a UID outside the canonical hex form"));
            metrics.acsAccessDenied().labelValues(readerIp).inc();
            return;
        }

        AccessDecision decision;
        try {
            decision = decisionService.decide(readerIp, uidOpt.get(), cardData);
        } catch (RuntimeException e) {
            logger.error("Unexpected error in access decision pipeline: {}", e.getMessage());
            safePublishStatus(readerIp,
                    error("internal-error", "access decision failed: " + e.getMessage()));
            metrics.acsAccessDenied().labelValues(readerIp).inc();
            return;
        }

        safePublishAccess(readerIp, toAccessEvent(decision, readerIp));
        for (StatusEvent se : decision.statusEvents()) {
            safePublishStatus(readerIp, se);
        }
        if (decision.granted()) {
            metrics.acsAccessGranted().labelValues(readerIp).inc();
        } else {
            metrics.acsAccessDenied().labelValues(readerIp).inc();
        }
    }

    // ---- internals --------------------------------------------------------

    AccessEvent toAccessEvent(AccessDecision d, String readerIp) {
        // NB: for denied events without a resolved owner, the user_dn /
        // user_display_name fields are left empty. See open item O4 in
        // v3-design.md: the current schema marks them required, but the Notify
        // Service still needs the denied event for the red LED.
        return new AccessEvent(
                nowIso(),
                readerIp,
                orEmpty(d.entryPointLocation()),
                orEmpty(d.transponderUid()),
                orEmpty(d.userId()),
                orEmpty(d.userDn()),
                orEmpty(d.userDisplayName()),
                d.granted() ? AccessEvent.STATUS_GRANTED : AccessEvent.STATUS_DENIED,
                d.notification());
    }

    private void safePublishAccess(String readerIp, AccessEvent event) {
        try {
            publisher.publishAccess(readerIp, event);
        } catch (MqttException e) {
            logger.warn("Failed to publish AccessEvent for reader {}: {}", readerIp, e.getMessage());
        }
    }

    private void safePublishStatus(String readerIp, StatusEvent event) {
        try {
            publisher.publishStatus(readerIp, event);
        } catch (MqttException e) {
            logger.warn("Failed to publish StatusEvent for reader {}: {}", readerIp, e.getMessage());
        }
    }

    private StatusEvent info(String status, String description) {
        return new StatusEvent(nowIso(), StatusEvent.SEVERITY_INFO, status, description);
    }

    private StatusEvent warn(String status, String description) {
        return new StatusEvent(nowIso(), StatusEvent.SEVERITY_WARNING, status, description);
    }

    private StatusEvent error(String status, String description) {
        return new StatusEvent(nowIso(), StatusEvent.SEVERITY_ERROR, status, description);
    }

    private String nowIso() {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }
}
