package de.oberdorf_itc.acs.mqtt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.FeigSdkTrace;
import de.oberdorf_itc.acs.config.ReaderInitConfig;
import de.oberdorf_itc.acs.config.Secret;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.util.function.Function;
import org.eclipse.paho.client.mqttv3.IMqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class MqttPublisherTest {

    private BrokerConfig config;
    private BrokerMetrics metrics;
    private IMqttClient mqttClient;
    private MqttPublisher publisher;

    @BeforeEach
    void setUp() throws Exception {
        config = new BrokerConfig(
                "0.0.0.0", 10005, true, true, 255, true, 120, 300,
                FeigSdkTrace.OFF, false, ReaderInitConfig.DISABLED,
                "mqtt.example.com", 1883, false, null, false,
                "test-client", null, Secret.of(null), 1, false, "oitc-acs",
                "localhost", 389, false, null,
                "cn=svc,dc=example,dc=com", Secret.of("pw"),
                4, 5, 10,
                "ou=ep,dc=example,dc=com", "ou=tr,dc=example,dc=com",
                "ou=users,dc=example,dc=com", "ou=roles,dc=example,dc=com",
                "ou=rules,dc=example,dc=com",
                true,
                "0.0.0.0", 8080,
                "UTC", "info", "/tmp");
        metrics = new BrokerMetrics(new PrometheusRegistry());
        mqttClient = Mockito.mock(IMqttClient.class);
        when(mqttClient.isConnected()).thenReturn(true);
        Function<String, IMqttClient> factory = url -> mqttClient;
        publisher = new MqttPublisher(config, metrics, factory);
        publisher.connect();
    }

    @Test
    void publishAccessUsesCorrectTopicQosAndRetain() throws Exception {
        AccessEvent event = new AccessEvent(
                "2026-12-01T10:00:00Z", "10.0.0.5", "Front Door", "ABCDEF12",
                "U000001", "uid=U000001,ou=users,dc=example,dc=com", "Jane Doe",
                AccessEvent.STATUS_GRANTED, true);

        publisher.publishAccess("10.0.0.5", event);

        ArgumentCaptor<MqttMessage> msg = ArgumentCaptor.forClass(MqttMessage.class);
        verify(mqttClient).publish(eq("oitc-acs/entrypoints/10.0.0.5/access"), msg.capture());
        assertEquals(1, msg.getValue().getQos());
        assertEquals(false, msg.getValue().isRetained());
    }

    @Test
    void publishStatusUsesCorrectTopic() throws Exception {
        StatusEvent event = new StatusEvent("2026-12-01T10:00:00Z", "info", "connected", "ok");

        publisher.publishStatus("10.0.0.5", event);

        verify(mqttClient).publish(eq("oitc-acs/entrypoints/10.0.0.5/status"), any(MqttMessage.class));
    }

    @Test
    void publishAccessIncrementsGrantedCounter() throws Exception {
        AccessEvent granted = new AccessEvent(
                "t", "10.0.0.5", "l", "ABCDEF12", "u", "uid=u,ou=users,dc=x,dc=y", "n",
                AccessEvent.STATUS_GRANTED, false);

        publisher.publishAccess("10.0.0.5", granted);

        double g = metrics.mqttMessagesSentAccessGranted().labelValues("10.0.0.5").get();
        double d = metrics.mqttMessagesSentAccessDenied().labelValues("10.0.0.5").get();
        assertEquals(1.0, g, 1e-9);
        assertEquals(0.0, d, 1e-9);
    }

    @Test
    void publishAccessIncrementsDeniedCounter() throws Exception {
        AccessEvent denied = new AccessEvent(
                "t", "10.0.0.5", "l", "ABCDEF12", "u", "uid=u,ou=users,dc=x,dc=y", "n",
                AccessEvent.STATUS_DENIED, false);

        publisher.publishAccess("10.0.0.5", denied);

        double g = metrics.mqttMessagesSentAccessGranted().labelValues("10.0.0.5").get();
        double d = metrics.mqttMessagesSentAccessDenied().labelValues("10.0.0.5").get();
        assertEquals(0.0, g, 1e-9);
        assertEquals(1.0, d, 1e-9);
    }

    @Test
    void publishStatusIncrementsReaderNotificationCounter() throws Exception {
        publisher.publishStatus("10.0.0.5",
                new StatusEvent("t", "info", "keepalive", "ok"));

        assertEquals(1.0,
                metrics.readerNotificationEvents().labelValues("10.0.0.5").get(),
                1e-9);
    }

    @Test
    void publishBrokerStatusUsesGeneralTopicWithoutIpValidation() throws Exception {
        StatusEvent event = new StatusEvent(
                "2026-12-01T10:00:00Z", StatusEvent.SEVERITY_INFO,
                "broker-started", "ACS Broker v3.0.0 started");

        publisher.publishBrokerStatus(event);

        verify(mqttClient).publish(eq("oitc-acs/general/status"), any(MqttMessage.class));
    }

    @Test
    void setLastWillRegistersWillOnConnect() throws Exception {
        // Build a fresh publisher so we can observe the connect() call.
        IMqttClient freshClient = Mockito.mock(IMqttClient.class);
        when(freshClient.isConnected()).thenReturn(true);
        MqttPublisher fresh = new MqttPublisher(config, metrics, url -> freshClient);
        StatusEvent will = new StatusEvent(
                "", StatusEvent.SEVERITY_ERROR,
                "broker-died", "ACS Broker v3.0.0 lost MQTT connection (last will)");
        fresh.setLastWill(will);

        fresh.connect();

        ArgumentCaptor<org.eclipse.paho.client.mqttv3.MqttConnectOptions> opts =
                ArgumentCaptor.forClass(org.eclipse.paho.client.mqttv3.MqttConnectOptions.class);
        verify(freshClient).connect(opts.capture());
        assertEquals("oitc-acs/general/status", opts.getValue().getWillDestination());
        String payload = new String(opts.getValue().getWillMessage().getPayload(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(payload.contains("\"timestamp\":\"\""), payload);
        assertTrue(payload.contains("\"status\":\"broker-died\""), payload);
        assertTrue(payload.contains("\"severity\":\"error\""), payload);
        assertEquals(1, opts.getValue().getWillMessage().getQos());
    }

    @Test
    void connectWithoutSetLastWillRegistersNoWill() throws Exception {
        // sanity: the publisher built in setUp() has no will, so its connect
        // should have gone through without setWill() being invoked.
        ArgumentCaptor<org.eclipse.paho.client.mqttv3.MqttConnectOptions> opts =
                ArgumentCaptor.forClass(org.eclipse.paho.client.mqttv3.MqttConnectOptions.class);
        verify(mqttClient).connect(opts.capture());
        assertNull(opts.getValue().getWillDestination());
    }

    @Test
    void invalidReaderIpIsRejected() {
        AccessEvent event = new AccessEvent(
                "t", "bogus", "l", "ABCDEF12", "u", "uid=u,ou=users,dc=x,dc=y", "n",
                AccessEvent.STATUS_GRANTED, false);

        assertThrows(IllegalArgumentException.class,
                () -> publisher.publishAccess("bogus", event));
        assertThrows(IllegalArgumentException.class,
                () -> publisher.publishStatus("1.2.3", new StatusEvent("t", "info", "s", "d")));
        assertThrows(IllegalArgumentException.class,
                () -> publisher.publishAccess("1.2.3.4/#", event));
    }

    @Test
    void invalidReaderIpDoesNotPublish() throws Exception {
        try {
            publisher.publishStatus("not-an-ip",
                    new StatusEvent("t", "info", "s", "d"));
        } catch (IllegalArgumentException expected) {
            // noop
        }
        verify(mqttClient, never()).publish(anyString(), any(MqttMessage.class));
    }

    @Test
    void publishBeforeConnectThrows() {
        MqttPublisher noConnect = new MqttPublisher(config, metrics, url -> mqttClient);
        assertThrows(IllegalStateException.class,
                () -> noConnect.publishStatus("10.0.0.5",
                        new StatusEvent("t", "info", "s", "d")));
    }
}
