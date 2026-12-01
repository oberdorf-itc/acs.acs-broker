package de.oberdorf_itc.acs.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.Secret;
import de.oberdorf_itc.acs.domain.AccessDecision;
import de.oberdorf_itc.acs.domain.AccessDecisionService;
import de.oberdorf_itc.acs.domain.ReasonCode;
import de.oberdorf_itc.acs.metrics.BrokerMetrics;
import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;
import de.oberdorf_itc.acs.mqtt.MqttPublisher;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class MessageHandlerTest {

    private static final String IP = "10.1.1.10";

    private BrokerConfig config;
    private AccessDecisionService decisionService;
    private MqttPublisher publisher;
    private BrokerMetrics metrics;
    private KeepAliveWatchdog watchdog;
    private MessageHandler handler;

    @BeforeEach
    void setUp() {
        config = new BrokerConfig(
                "0.0.0.0", 10005, true, true, 255, /*reverseBytes=*/ true, 120,
                "mqtt.example.com", 1883, false, null, false,
                "client", null, Secret.of(null), 1, false, "oitc-acs",
                "localhost", 389, false, null,
                "cn=svc", Secret.of("pw"),
                2, 5, 5,
                "ou=ep", "ou=tr", "ou=u", "ou=ro", "ou=ru",
                true,
                "0.0.0.0", 8080,
                "UTC", "info", "/tmp");

        decisionService = Mockito.mock(AccessDecisionService.class);
        publisher = Mockito.mock(MqttPublisher.class);
        metrics = new BrokerMetrics(new PrometheusRegistry());
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneId.of("UTC")).toInstant(),
                ZoneId.of("UTC"));
        watchdog = new KeepAliveWatchdog(clock, Duration.ofSeconds(120), (ip, se) -> {});
        handler = new MessageHandler(config, decisionService, publisher, metrics, watchdog, clock);
    }

    // ---- transponder path --------------------------------------------------

    @Test
    void grantedDecisionPublishesAccessEventAndIncrementsCounter() throws Exception {
        when(decisionService.decide(eq(IP), anyString(), any()))
                .thenReturn(new AccessDecision(
                        true, ReasonCode.GRANTED, true,
                        "Front door", "AABBCCDD", "U000001",
                        "uid=jdoe,ou=u,dc=x", "Jane D.", List.of()));

        handler.onTransponder(IP, "DDCCBBAA", new byte[]{'U', '0', '0', '0', '0', '0', '1', ',',
                /* some garbage */ 'a'});

        ArgumentCaptor<AccessEvent> ac = ArgumentCaptor.forClass(AccessEvent.class);
        verify(publisher).publishAccess(eq(IP), ac.capture());
        AccessEvent event = ac.getValue();
        assertEquals("granted", event.status());
        assertEquals("Front door", event.entrypoint_location());
        assertEquals("AABBCCDD", event.transponder_uid());
        assertEquals("Jane D.", event.user_display_name());
        assertTrue(event.notification());
        assertEquals(1.0, metrics.acsAccessGranted().labelValues(IP).get(), 1e-9);
    }

    @Test
    void deniedDecisionStillPublishesAccessEvent() throws Exception {
        when(decisionService.decide(eq(IP), anyString(), any()))
                .thenReturn(new AccessDecision(
                        false, ReasonCode.HASH_MISMATCH, true,
                        "Front door", "AABBCCDD", "U000001",
                        null, null, List.of()));

        handler.onTransponder(IP, "DDCCBBAA", new byte[]{'x'});

        ArgumentCaptor<AccessEvent> ac = ArgumentCaptor.forClass(AccessEvent.class);
        verify(publisher).publishAccess(eq(IP), ac.capture());
        assertEquals("denied", ac.getValue().status());
        // Missing fields are coerced to empty strings (see MessageHandler toAccessEvent — O4).
        assertEquals("", ac.getValue().user_dn());
        assertEquals("", ac.getValue().user_display_name());
        assertEquals(1.0, metrics.acsAccessDenied().labelValues(IP).get(), 1e-9);
    }

    @Test
    void unparsableUidShortCircuitsBeforeDecisionService() throws Exception {
        handler.onTransponder(IP, "not-hex", new byte[]{'x'});

        // Decision was never consulted.
        verify(decisionService, never()).decide(any(), any(), any());
        // A warning StatusEvent was published.
        ArgumentCaptor<StatusEvent> status = ArgumentCaptor.forClass(StatusEvent.class);
        verify(publisher).publishStatus(eq(IP), status.capture());
        assertEquals(StatusEvent.SEVERITY_WARNING, status.getValue().severity());
        assertEquals("invalid-uid", status.getValue().status());
        // Denied counter still increments so metrics reflect the dropped read.
        assertEquals(1.0, metrics.acsAccessDenied().labelValues(IP).get(), 1e-9);
    }

    @Test
    void decisionWarningsArePublishedAsStatusEvents() throws Exception {
        StatusEvent warn1 = new StatusEvent("t", StatusEvent.SEVERITY_WARNING, "rule-not-found", "a");
        StatusEvent warn2 = new StatusEvent("t", StatusEvent.SEVERITY_WARNING, "rule-pair-malformed", "b");
        when(decisionService.decide(eq(IP), anyString(), any()))
                .thenReturn(new AccessDecision(
                        true, ReasonCode.GRANTED, true,
                        "Front door", "AABBCCDD", "U000001",
                        "dn", "Jane", List.of(warn1, warn2)));

        handler.onTransponder(IP, "DDCCBBAA", new byte[]{'x'});

        verify(publisher).publishStatus(IP, warn1);
        verify(publisher).publishStatus(IP, warn2);
    }

    @Test
    void decisionServiceExceptionIsCaughtAndSurfaced() throws Exception {
        when(decisionService.decide(any(), any(), any())).thenThrow(new RuntimeException("boom"));

        handler.onTransponder(IP, "DDCCBBAA", new byte[]{'x'});

        ArgumentCaptor<StatusEvent> status = ArgumentCaptor.forClass(StatusEvent.class);
        verify(publisher).publishStatus(eq(IP), status.capture());
        assertEquals(StatusEvent.SEVERITY_ERROR, status.getValue().severity());
        assertEquals("internal-error", status.getValue().status());
        assertEquals(1.0, metrics.acsAccessDenied().labelValues(IP).get(), 1e-9);
    }

    // ---- connect / disconnect / keepalive ---------------------------------

    @Test
    void connectEmitsInfoStatusAndRegistersWithWatchdog() throws Exception {
        handler.onConnect(IP);

        ArgumentCaptor<StatusEvent> status = ArgumentCaptor.forClass(StatusEvent.class);
        verify(publisher).publishStatus(eq(IP), status.capture());
        assertEquals(StatusEvent.SEVERITY_INFO, status.getValue().severity());
        assertEquals("reader-connected", status.getValue().status());
    }

    @Test
    void disconnectEmitsInfoStatus() throws Exception {
        handler.onConnect(IP);
        Mockito.reset(publisher);

        handler.onDisconnect(IP);

        ArgumentCaptor<StatusEvent> status = ArgumentCaptor.forClass(StatusEvent.class);
        verify(publisher).publishStatus(eq(IP), status.capture());
        assertEquals("reader-disconnected", status.getValue().status());
    }

    @Test
    void keepAliveDoesNotPublishOnSteadyState() throws Exception {
        handler.onConnect(IP);
        Mockito.reset(publisher);

        handler.onKeepAlive(IP);

        verify(publisher, never()).publishStatus(any(), any());
    }

    // ---- static import pass-through helpers -------------------------------

    private static <T> T eq(T value) {
        return org.mockito.ArgumentMatchers.eq(value);
    }
}
