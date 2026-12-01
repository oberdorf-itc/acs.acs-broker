package de.oberdorf_itc.acs.mqtt;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.eclipse.paho.client.mqttv3.IMqttClient;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes {@link AccessEvent}/{@link StatusEvent} payloads to the broker's
 * MQTT topics. The class owns a single {@link IMqttClient} instance and is
 * thread-safe for publishing once {@link #connect()} has succeeded.
 */
public class MqttPublisher {

    private static final Logger logger = LoggerFactory.getLogger(MqttPublisher.class);

    /** IPv4 dotted-quad, 0.0.0.0 .. 255.255.255.255. Blocks MQTT wildcards and slashes. */
    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    private final BrokerConfig config;
    private final BrokerMetrics metrics;
    private final Function<String, IMqttClient> clientFactory;
    private IMqttClient mqttClient;
    private String mqttBroker;
    private StatusEvent lastWillEvent;

    public MqttPublisher(BrokerConfig config, BrokerMetrics metrics) {
        this(config, metrics, defaultFactory(config));
    }

    /** Test seam: injects a client factory keyed by the resolved broker URL. */
    MqttPublisher(BrokerConfig config, BrokerMetrics metrics, Function<String, IMqttClient> clientFactory) {
        this.config = config;
        this.metrics = metrics;
        this.clientFactory = clientFactory;
    }

    /**
     * Sets the MQTT Last Will and Testament the broker registers on its next
     * {@link #connect()} call. The will is published by the MQTT broker on the
     * {@code {PREFIX}/general/status} topic whenever the TCP session to this
     * client dies without a clean DISCONNECT — i.e. crashes, {@code kill -9},
     * network loss, host hard-reset.
     *
     * <p>Must be called <em>before</em> {@link #connect()}. QoS and retain are
     * taken from the broker configuration so the will is visible to late
     * subscribers that connect after the crash.</p>
     */
    public void setLastWill(StatusEvent event) {
        this.lastWillEvent = event;
    }

    public void connect() throws MqttException, GeneralSecurityException, IOException {
        MqttConnectOptions connOpts = new MqttConnectOptions();
        connOpts.setCleanSession(true);
        connOpts.setAutomaticReconnect(true);
        connOpts.setConnectionTimeout(10);
        connOpts.setKeepAliveInterval(60);

        if (lastWillEvent != null) {
            String willTopic = config.mqttTopicPrefix() + "/general/status";
            byte[] willPayload = JsonUtil.toJson(lastWillEvent).getBytes(StandardCharsets.UTF_8);
            connOpts.setWill(willTopic, willPayload, config.mqttQos(), config.mqttRetain());
            logger.info("MQTT last will registered on {}", willTopic);
        }

        String scheme = config.mqttTls() ? "ssl://" : "tcp://";
        this.mqttBroker = scheme + config.mqttServer() + ":" + config.mqttPort();

        if (config.mqttTls()) {
            if (config.mqttTlsInsecure()) {
                logger.warn("MQTT_TLS_INSECURE=true: hostname verification is disabled. Do not use in production.");
                connOpts.setHttpsHostnameVerificationEnabled(false);
            }
            if (config.mqttCacertPath() != null) {
                connOpts.setSocketFactory(buildSslContext(config.mqttCacertPath()).getSocketFactory());
            }
        }

        logger.info("MQTT broker: {}", mqttBroker);

        if (config.mqttUsername() != null && config.mqttPassword().isPresent()) {
            logger.debug("MQTT username: set, password: set");
            connOpts.setUserName(config.mqttUsername());
            connOpts.setPassword(config.mqttPassword().reveal().toCharArray());
        } else {
            logger.debug("MQTT username: not set");
        }

        this.mqttClient = clientFactory.apply(mqttBroker);
        mqttClient.connect(connOpts);
        logger.info("Connected to MQTT broker at {}", mqttBroker);
    }

    public void disconnect() throws MqttException {
        if (mqttClient != null && mqttClient.isConnected()) {
            mqttClient.disconnect();
            logger.info("Disconnected from MQTT broker at {}", mqttBroker);
        }
    }

    public void publishStatus(String readerIp, StatusEvent event) throws MqttException {
        String topic = topic(readerIp, "status");
        metrics.readerNotificationEvents().labelValues(readerIp).inc();
        publish(topic, JsonUtil.toJson(event));
    }

    public void publishAccess(String readerIp, AccessEvent event) throws MqttException {
        String topic = topic(readerIp, "access");
        if (AccessEvent.STATUS_GRANTED.equals(event.status())) {
            metrics.mqttMessagesSentAccessGranted().labelValues(readerIp).inc();
        } else {
            metrics.mqttMessagesSentAccessDenied().labelValues(readerIp).inc();
        }
        publish(topic, JsonUtil.toJson(event));
    }

    /**
     * Publishes a broker-wide status event to {@code {PREFIX}/general/status}.
     * Used for lifecycle events (startup, shutdown, LDAP unreachable etc.)
     * that are not tied to a specific reader IP.
     */
    public void publishBrokerStatus(StatusEvent event) throws MqttException {
        String topic = config.mqttTopicPrefix() + "/general/status";
        publish(topic, JsonUtil.toJson(event));
    }

    private String topic(String readerIp, String leaf) {
        if (readerIp == null || !IPV4.matcher(readerIp).matches()) {
            throw new IllegalArgumentException("Invalid IPv4 address for topic: " + readerIp);
        }
        return config.mqttTopicPrefix() + "/entrypoints/" + readerIp + "/" + leaf;
    }

    private void publish(String topic, String jsonPayload) throws MqttException {
        if (mqttClient == null || !mqttClient.isConnected()) {
            throw new IllegalStateException("MQTT client is not connected");
        }
        MqttMessage msg = new MqttMessage(jsonPayload.getBytes(StandardCharsets.UTF_8));
        msg.setQos(config.mqttQos());
        msg.setRetained(config.mqttRetain());
        mqttClient.publish(topic, msg);
        metrics.mqttMessagesSent().inc();
        logger.debug("Published message to topic {} (qos={}, retain={}, {} bytes)",
                topic, msg.getQos(), msg.isRetained(), msg.getPayload().length);
        logger.trace("Payload for {}: {}", topic, jsonPayload);
    }

    private static SSLContext buildSslContext(String cacertPath) throws GeneralSecurityException, IOException {
        CertificateFactory certFactory = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs;
        try (InputStream certInput = new FileInputStream(cacertPath)) {
            certs = certFactory.generateCertificates(certInput);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        int index = 0;
        for (Certificate cert : certs) {
            trustStore.setCertificateEntry("mqtt_ca_" + index++, cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
        return sslContext;
    }

    private static Function<String, IMqttClient> defaultFactory(BrokerConfig config) {
        return brokerUrl -> {
            try {
                String clientId = config.mqttClientId() != null ? config.mqttClientId() : MqttClient.generateClientId();
                MqttDefaultFilePersistence persistence = new MqttDefaultFilePersistence(config.tmpDir());
                return new MqttClient(brokerUrl, clientId, persistence);
            } catch (MqttException e) {
                throw new RuntimeException("Failed to create MQTT client", e);
            }
        };
    }
}
