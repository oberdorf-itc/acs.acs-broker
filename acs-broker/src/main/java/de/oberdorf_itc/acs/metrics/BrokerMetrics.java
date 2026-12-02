package de.oberdorf_itc.acs.metrics;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Info;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

/**
 * Bundles the Prometheus counters used by the broker. Each counter is created
 * once in the constructor so callers don't need to look them up by name or
 * carry a {@code Map<String, Counter>} through the application.
 */
public final class BrokerMetrics {

    private final Info serviceInfo;
    private final Counter mqttMessagesSent;
    private final Counter mqttMessagesSentAccessGranted;
    private final Counter mqttMessagesSentAccessDenied;
    private final Counter acsAccessGranted;
    private final Counter acsAccessDenied;
    private final Counter readerNotificationEvents;
    private final Counter readerHostInit;

    public BrokerMetrics(PrometheusRegistry registry) {
        this.serviceInfo = Info.builder()
                .name("service_info")
                .help("Information about the service")
                .labelNames("version", "author", "status", "timezone")
                .register(registry);
        this.mqttMessagesSent = Counter.builder()
                .name("mqtt_messages_sent")
                .help("Count all sent MQTT messages")
                .register(registry);
        this.mqttMessagesSentAccessGranted = Counter.builder()
                .name("mqtt_messages_sent_access_granted")
                .help("Count all sent MQTT messages for access granted events")
                .labelNames("entrypoint_ip")
                .register(registry);
        this.mqttMessagesSentAccessDenied = Counter.builder()
                .name("mqtt_messages_sent_access_denied")
                .help("Count all sent MQTT messages for access denied events")
                .labelNames("entrypoint_ip")
                .register(registry);
        this.acsAccessGranted = Counter.builder()
                .name("acs_access_granted")
                .help("Count all access granted events received by transponders")
                .labelNames("entrypoint_ip")
                .register(registry);
        this.acsAccessDenied = Counter.builder()
                .name("acs_access_denied")
                .help("Count all access denied events received by transponders")
                .labelNames("entrypoint_ip")
                .register(registry);
        this.readerNotificationEvents = Counter.builder()
                .name("reader_notification_events")
                .help("Count all reader notification events")
                .labelNames("entrypoint_ip")
                .register(registry);
        this.readerHostInit = Counter.builder()
                .name("reader_host_init")
                .help("Reader host-mode initializations at startup by result (ok, failed, skipped)")
                .labelNames("entrypoint_ip", "result")
                .register(registry);
    }

    public void setServiceInfo(String version, String author, String status, String timezone) {
        serviceInfo.addLabelValues(version, author, status, timezone);
    }

    public Counter mqttMessagesSent() {
        return mqttMessagesSent;
    }

    public Counter mqttMessagesSentAccessGranted() {
        return mqttMessagesSentAccessGranted;
    }

    public Counter mqttMessagesSentAccessDenied() {
        return mqttMessagesSentAccessDenied;
    }

    public Counter acsAccessGranted() {
        return acsAccessGranted;
    }

    public Counter acsAccessDenied() {
        return acsAccessDenied;
    }

    public Counter readerNotificationEvents() {
        return readerNotificationEvents;
    }

    public Counter readerHostInit() {
        return readerHostInit;
    }
}
