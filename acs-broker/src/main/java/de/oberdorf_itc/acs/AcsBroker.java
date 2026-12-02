package de.oberdorf_itc.acs;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.ConfigLoader;
import de.oberdorf_itc.acs.domain.AccessDecisionService;
import de.oberdorf_itc.acs.domain.RuleEvaluator;
import de.oberdorf_itc.acs.ldap.LdapService;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.StatusEvent;
import de.oberdorf_itc.acs.mqtt.MqttPublisher;
import de.oberdorf_itc.acs.reader.FeigSdkReaderHostClient;
import de.oberdorf_itc.acs.reader.KeepAliveWatchdog;
import de.oberdorf_itc.acs.reader.MessageHandler;
import de.oberdorf_itc.acs.reader.ReaderInitializer;
import de.oberdorf_itc.acs.reader.ReaderMessageServer;
import de.oberdorf_itc.helpers.Manifest_helper;
import io.prometheus.metrics.exporter.httpserver.HTTPServer;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CountDownLatch;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point and process-level orchestrator.
 *
 * <p>Startup order:</p>
 * <ol>
 *   <li>load configuration + manifest version;</li>
 *   <li>register JVM + ACS Prometheus metrics, start the HTTP exporter;</li>
 *   <li>connect to the MQTT broker;</li>
 *   <li>connect to LDAP (pool + TLS);</li>
 *   <li>build the {@link AccessDecisionService} with a timezone-pinned
 *       {@link Clock};</li>
 *   <li>host-mode initialization of the readers assigned to this broker
 *       ({@link ReaderInitializer}, v3-design D13): reader info + CPU reset
 *       before the listener accepts notifications;</li>
 *   <li>assemble the reader side ({@link KeepAliveWatchdog},
 *       {@link MessageHandler}, {@link ReaderMessageServer}) and start the
 *       FEIG listener.</li>
 * </ol>
 *
 * <p>Shutdown order (reverse of start, per v3-design §11 Step 5): reader →
 * MQTT → LDAP → Prometheus exporter. Each step catches its own errors so one
 * failing component cannot block the others.</p>
 */
public final class AcsBroker {

    private static final Logger logger = LoggerFactory.getLogger(AcsBroker.class);

    private AcsBroker() {}

    public static void main(String[] args) throws Exception {
        Manifest_helper mf = new Manifest_helper();
        logger.info("OITC Access Control System: ACS Broker v{} started", mf.getImplementationVersion());
        logger.info("(C) Copyright by Michael Oberdorf IT-Consulting 2015-2027, https://www.oberdorf-itc.de/");

        BrokerConfig config = ConfigLoader.fromSystemEnv();
        ZoneId tz = ZoneId.of(config.tz());
        Clock clock = Clock.system(tz);

        PrometheusRegistry registry = PrometheusRegistry.defaultRegistry;
        JvmMetrics.builder().register(registry);
        BrokerMetrics metrics = new BrokerMetrics(registry);
        metrics.setServiceInfo(
                mf.getImplementationVersion(),
                "Michael Oberdorf <info@oberdorf-itc.de>",
                "production",
                config.tz());

        HTTPServer prometheusExporter = HTTPServer.builder()
                .port(config.prometheusListenerPort())
                .inetAddress(InetAddress.getByName(config.prometheusListenerAddr()))
                .registry(registry)
                .buildAndStart();
        logger.info("Prometheus metrics listener started on http://{}:{}/metrics",
                config.prometheusListenerAddr(), config.prometheusListenerPort());

        String version = mf.getImplementationVersion();
        MqttPublisher mqttPublisher = new MqttPublisher(config, metrics);
        // The will payload is fixed at connect time, so a timestamp would show
        // the start time instead of the moment the connection was lost.
        // Leave it empty; consumers rely on the broker's delivery time.
        mqttPublisher.setLastWill(new StatusEvent(
                "",
                StatusEvent.SEVERITY_ERROR,
                "broker-died",
                "ACS Broker v" + version + " lost MQTT connection (last will)"));
        mqttPublisher.connect();

        LdapService ldap = LdapService.connect(config);

        AccessDecisionService decisionService = new AccessDecisionService(
                ldap,
                new RuleEvaluator(clock),
                clock,
                config.acsNotificationDefault());

        // Like the legacy server: reset the readers before the listener starts,
        // so data cached in the reader while the broker was down is dropped.
        new ReaderInitializer(
                config.readerInit(),
                ldap::findReaderEndpointsForBroker,
                new FeigSdkReaderHostClient(config.feigSdkTrace()),
                metrics,
                (ip, event) -> publishStatusQuietly(mqttPublisher, ip, event),
                clock).run();

        KeepAliveWatchdog watchdog = new KeepAliveWatchdog(
                clock,
                Duration.ofSeconds(config.feigKeepaliveTimeoutSeconds()),
                Duration.ofSeconds(config.feigKeepaliveSummaryIntervalSeconds()),
                (ip, event) -> publishStatusQuietly(mqttPublisher, ip, event));

        MessageHandler handler = new MessageHandler(
                config, decisionService, mqttPublisher, metrics, watchdog, clock);

        ReaderMessageServer readerServer = new ReaderMessageServer(
                config, watchdog, ReaderMessageServer.DEFAULT_ADAPTER_FACTORY, handler);
        readerServer.start();

        publishBrokerStatusQuietly(mqttPublisher, clock,
                StatusEvent.SEVERITY_INFO, "broker-started",
                "ACS Broker v" + version + " started");

        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("Shutdown signal received — stopping broker");
            try {
                readerServer.stop();
            } catch (RuntimeException e) {
                logger.warn("Reader server stop failed: {}", e.getMessage());
            }
            // Publish the stop event while the MQTT client is still up; order
            // matters because MqttPublisher.disconnect() closes the connection.
            publishBrokerStatusQuietly(mqttPublisher, clock,
                    StatusEvent.SEVERITY_INFO, "broker-stopped",
                    "ACS Broker v" + version + " stopping");
            try {
                mqttPublisher.disconnect();
            } catch (MqttException e) {
                logger.warn("MQTT disconnect failed: {}", e.getMessage());
            }
            try {
                ldap.close();
            } catch (RuntimeException e) {
                logger.warn("LDAP close failed: {}", e.getMessage());
            }
            try {
                prometheusExporter.stop();
            } catch (RuntimeException e) {
                logger.warn("Prometheus exporter stop failed: {}", e.getMessage());
            }
            shutdown.countDown();
        }, "acs-broker-shutdown"));

        logger.info("Broker is up. Waiting on reader notifications at {}:{}.",
                config.feigListenerAddr(), config.feigListenerPort());
        shutdown.await();
        logger.info("Shutdown complete.");
    }

    private static void publishStatusQuietly(MqttPublisher publisher, String readerIp, StatusEvent event) {
        try {
            publisher.publishStatus(readerIp, event);
        } catch (MqttException e) {
            logger.warn("Failed to publish status for {}: {}", readerIp, e.getMessage());
        }
    }

    private static void publishBrokerStatusQuietly(MqttPublisher publisher, Clock clock,
                                                   String severity, String status, String description) {
        String ts = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
        StatusEvent event = new StatusEvent(ts, severity, status, description);
        try {
            publisher.publishBrokerStatus(event);
        } catch (MqttException e) {
            logger.warn("Failed to publish broker status '{}': {}", status, e.getMessage());
        }
    }
}
