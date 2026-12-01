package de.oberdorf_itc.acs;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.ConfigLoader;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.mqtt.MqttPublisher;
import de.oberdorf_itc.helpers.Manifest_helper;
import io.prometheus.metrics.exporter.httpserver.HTTPServer;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.net.InetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AcsBroker {

    private static final Logger logger = LoggerFactory.getLogger(AcsBroker.class);

    private AcsBroker() {}

    public static void main(String[] args) throws Exception {
        Manifest_helper mf = new Manifest_helper();
        logger.info("OITC Access Control System: ACS Broker v{} started", mf.getImplementationVersion());
        logger.info("(C) Copyright by Michael Oberdorf IT-Consulting 2015-2027, https://www.oberdorf-itc.de/");

        BrokerConfig config = ConfigLoader.fromSystemEnv();

        PrometheusRegistry registry = PrometheusRegistry.defaultRegistry;
        JvmMetrics.builder().register(registry);
        BrokerMetrics metrics = new BrokerMetrics(registry);
        metrics.setServiceInfo(mf.getImplementationVersion(), "Michael Oberdorf <info@oberdorf-itc.de>", "production", config.tz());

        HTTPServer prometheusExporter = HTTPServer.builder()
                .port(config.prometheusListenerPort())
                .inetAddress(InetAddress.getByName(config.prometheusListenerAddr()))
                .registry(registry)
                .buildAndStart();
        logger.info("Prometheus metrics listener started on http://{}:{}/metrics",
                config.prometheusListenerAddr(), config.prometheusListenerPort());

        MqttPublisher mqttPublisher = new MqttPublisher(config, metrics);
        mqttPublisher.connect();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                mqttPublisher.disconnect();
            } catch (Exception e) {
                logger.warn("Error disconnecting from MQTT broker: {}", e.getMessage());
            }
            prometheusExporter.stop();
        }, "acs-broker-shutdown"));

        // Reader notification listener wiring arrives in Step 4; block the main thread.
        logger.info("Broker is up. Waiting for reader integration (Step 4).");
        Thread.currentThread().join();
    }
}
