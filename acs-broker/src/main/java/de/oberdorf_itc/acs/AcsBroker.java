package de.oberdorf_itc.acs;

import de.oberdorf_itc.acs.mqtt.MqttPublisher;
import de.oberdorf_itc.acs.reader.ReaderMessageServer;
import de.oberdorf_itc.helpers.Manifest_helper;
import de.oberdorf_itc.helpers.PropertiesFromEnvironment;
import io.prometheus.metrics.exporter.httpserver.HTTPServer;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.core.metrics.Info;
import io.prometheus.metrics.core.metrics.Counter;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Map;
import java.util.HashMap;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AcsBroker {
    private final static Logger logger = LoggerFactory.getLogger(de.oberdorf_itc.acs.AcsBroker.class);
    private static Map<String, Object> configuration = new HashMap<String, Object>();
    private static Map<String, Counter> metrics = new HashMap<String, Counter>();
    private static Info service_info;
    private static HTTPServer prometheus_exporter;

    public static void main(String[] args) {
        // read value of Implementation-Version from META-INF/MANIFEST.MF of this class
        Manifest_helper MF = new Manifest_helper();
        logger.info("OITC Access Control System: ACS Broker v{} started", MF.getImplementationVersion());
        logger.info("(C) Copyright by Michael Oberdorf IT-Consulting 2015-2027, https://www.oberdorf-itc.de/)");

        // read environment variables and store them in the configuration map
        PropertiesFromEnvironment.readEnvironment();
        PropertiesFromEnvironment.readFiles();
        configuration = PropertiesFromEnvironment.getConfiguration();

        // initialize Prometheus exporter
        try {
            initializePrometheusExporter();
        } catch (IOException e) {
            logger.error("Error initializing Prometheus exporter: {}", e.getMessage());
            System.exit(1);
        }
        service_info.addLabelValues(MF.getImplementationVersion(), "Michael Oberdorf <info@oberdorf-itc.de>", "production", (String) configuration.get("TZ"));

        // connect to MQTT
        MqttPublisher mqttPublisher = new MqttPublisher(configuration, metrics);
        try {
            mqttPublisher.connect();
        } catch (Exception e) {
            logger.error("Error connecting to MQTT broker: {}", e.getMessage());
            System.exit(1);
        }

        // Implements the FedmTaskListener interface from de.feig so that the FEIG SDK
        // can invoke callback methods when the RFID reader sends data.
        ReaderMessageServer server = new ReaderMessageServer(configuration, mqttPublisher);
        server.start();

        // add shutdown hook to disconnect from MQTT broker when the application is stopped
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                mqttPublisher.disconnect();
                prometheus_exporter.stop();
            } catch (MqttException e) {
                logger.error("Error disconnecting from MQTT broker: {}", e.getMessage());
            }
        }));
    }

    /**
     * Initialize prometheus exporter to expose metrics on the configured address and port. Register JVM metrics to monitor the performance of the service.
     * @param None
     * @return None
     * @throws IOException if an I/O error occurs while initializing the Prometheus exporter
     */
    private static void initializePrometheusExporter() throws IOException {
        logger.trace("Method: initializePrometheusExporter()");

        JvmMetrics.builder().register();
        prometheus_exporter = HTTPServer.builder()
            .port((int) configuration.get("PROMETHEUS_LISTENER_PORT"))
            .inetAddress(InetAddress.getByName((String) configuration.get("PROMETHEUS_LISTENER_ADDR")))
            .buildAndStart();
        logger.info("Prometheus metrics listener started on http://{}:{}/metrics", configuration.get("PROMETHEUS_LISTENER_ADDR"), configuration.get("PROMETHEUS_LISTENER_PORT"));
        // Thread.currentThread().join();


        service_info = Info.builder()
            .name("service_info")
            .help("Information about the service")
            .labelNames("version", "author", "status", "timezone")
            .register();

        metrics.put("mqtt_messages_sent", Counter.builder()
            .name("mqtt_messages_sent")
            .help("Count all sent MQTT messages")
            .register()
        );
        metrics.put("mqtt_messages_sent_access_granted", Counter.builder()
            .name("mqtt_messages_sent_access_granted")
            .help("Count all sent MQTT messages for access granted events")
            .labelNames("entrypoint_ip")
            .register()
        );
        metrics.put("mqtt_messages_sent_access_denied", Counter.builder()
            .name("mqtt_messages_sent_access_denied")
            .help("Count all sent MQTT messages for access denied events")
            .labelNames("entrypoint_ip")
            .register()
        );
        metrics.put("acs_access_granted", Counter.builder()
            .name("acs_access_granted")
            .help("Count all access granted events received by transponders")
            .labelNames("entrypoint_ip")
            .register()
        );
        metrics.put("acs_access_denied", Counter.builder()
            .name("acs_access_denied")
            .help("Count all access denied events received by transponders")
            .labelNames("entrypoint_ip")
            .register()
        );
        metrics.put("reader_notification_events", Counter.builder()
            .name("reader_notification_events")
            .help("Count all reader notification events")
            .labelNames("entrypoint_ip")
            .register()
        );
    }
}
