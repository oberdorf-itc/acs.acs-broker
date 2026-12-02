package de.oberdorf_itc.acs.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {

    private Map<String, String> minimal() {
        Map<String, String> env = new HashMap<>();
        env.put("MQTT_TOPIC_PREFIX", "oitc-acs");
        env.put("LDAP_USERDN", "cn=svc,dc=example,dc=com");
        env.put("LDAP_PASSWORD", "ldap-pw");
        env.put("LDAP_BASEDN_ENTRY_POINTS", "ou=ep,dc=example,dc=com");
        env.put("LDAP_BASEDN_TRANSPONDERS", "ou=tr,dc=example,dc=com");
        env.put("LDAP_BASEDN_USERS", "ou=users,dc=example,dc=com");
        env.put("LDAP_BASEDN_ACCESS_ROLES", "ou=roles,dc=example,dc=com");
        env.put("LDAP_BASEDN_ACCESS_RULES", "ou=rules,dc=example,dc=com");
        return env;
    }

    @Test
    void defaultsAreApplied() {
        BrokerConfig cfg = ConfigLoader.load(minimal());

        assertEquals("0.0.0.0", cfg.feigListenerAddr());
        assertEquals(10005, cfg.feigListenerPort());
        assertTrue(cfg.feigTcpKeepalive());
        assertEquals(255, cfg.feigBrmQueueMax());
        assertEquals(120, cfg.feigKeepaliveTimeoutSeconds());
        assertEquals(300, cfg.feigKeepaliveSummaryIntervalSeconds());
        assertEquals("localhost", cfg.mqttServer());
        assertEquals(1883, cfg.mqttPort());
        assertFalse(cfg.mqttTls());
        assertEquals(1, cfg.mqttQos());
        assertFalse(cfg.mqttRetain());
        assertEquals("UTC", cfg.tz());
        assertEquals("info", cfg.logLevel());
        assertTrue(cfg.acsNotificationDefault());
        assertNull(cfg.mqttClientId());
        assertFalse(cfg.mqttPassword().isPresent());
        assertEquals(4, cfg.ldapConnectionPoolSize());
        assertEquals(5, cfg.ldapConnectTimeoutSeconds());
        assertEquals(10, cfg.ldapResponseTimeoutSeconds());
        assertEquals(FeigSdkTrace.OFF, cfg.feigSdkTrace());
        assertFalse(cfg.feigProtocolLog());
        assertEquals(ReaderInitConfig.DISABLED, cfg.readerInit());
        assertFalse(cfg.readerInit().enabled());
    }

    @Test
    void readerInitIsParsed() {
        Map<String, String> env = minimal();
        env.put("ACS_BROKER_ID", "81a9b77f-9841-4758-bd61-6c757960235e");
        env.put("FEIG_READER_RESET_ON_STARTUP", "false");
        env.put("FEIG_READER_HOST_TIMEOUT_SECONDS", "8");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals(new ReaderInitConfig("81a9b77f-9841-4758-bd61-6c757960235e", false, 8), cfg.readerInit());
        assertTrue(cfg.readerInit().enabled());
    }

    @Test
    void readerInitDefaultsWithBrokerId() {
        Map<String, String> env = minimal();
        env.put("ACS_BROKER_ID", "broker-1");
        env.put("FEIG_READER_HOST_TIMEOUT_SECONDS", "0");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertTrue(cfg.readerInit().cpuReset());
        assertEquals(ReaderInitConfig.DEFAULT_TIMEOUT_SECONDS, cfg.readerInit().timeoutSeconds());
    }

    @Test
    void invalidBrokerIdRaises() {
        Map<String, String> env = minimal();
        env.put("ACS_BROKER_ID", "broker)(objectClass=*");

        assertThrows(ConfigLoader.ConfigException.class, () -> ConfigLoader.load(env));
    }

    @Test
    void feigSdkLoggingIsParsed() {
        Map<String, String> env = minimal();
        env.put("FEIG_SDK_TRACE", "feisp-communication, fedm-error");
        env.put("FEIG_SDK_TRACE_PATH", "/tmp/feig-trace");
        env.put("FEIG_PROTOCOL_LOG", "true");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals(new FeigSdkTrace(true, false, false, false, true, "/tmp/feig-trace"), cfg.feigSdkTrace());
        assertTrue(cfg.feigProtocolLog());
    }

    @Test
    void typesAreParsed() {
        Map<String, String> env = minimal();
        env.put("MQTT_PORT", "8883");
        env.put("MQTT_TLS", "true");
        env.put("MQTT_QOS", "2");
        env.put("MQTT_RETAIN", "false");
        env.put("FEIG_BRM_QUEUE_MAX", "42");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals(8883, cfg.mqttPort());
        assertTrue(cfg.mqttTls());
        assertEquals(2, cfg.mqttQos());
        assertFalse(cfg.mqttRetain());
        assertEquals(42, cfg.feigBrmQueueMax());
    }

    @Test
    void invalidIntFallsBackToDefault() {
        Map<String, String> env = minimal();
        env.put("MQTT_PORT", "not-a-port");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals(1883, cfg.mqttPort());
    }

    @Test
    void invalidBooleanFallsBackToDefault() {
        Map<String, String> env = minimal();
        env.put("MQTT_TLS", "truthy");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertFalse(cfg.mqttTls());
    }

    @Test
    void missingRequiredFieldsRaise() {
        Map<String, String> env = minimal();
        env.remove("MQTT_TOPIC_PREFIX");
        env.remove("LDAP_PASSWORD");

        ConfigLoader.ConfigException e =
                assertThrows(ConfigLoader.ConfigException.class, () -> ConfigLoader.load(env));
        assertTrue(e.getMessage().contains("MQTT_TOPIC_PREFIX"));
        assertTrue(e.getMessage().contains("LDAP_PASSWORD"));
    }

    @Test
    void fileSuffixOverridesPlainVariable(@TempDir Path tmp) throws Exception {
        Path pwFile = tmp.resolve("mqtt.pw");
        Files.writeString(pwFile, "s3cret\n");

        Map<String, String> env = minimal();
        env.put("MQTT_PASSWORD", "ignored");
        env.put("MQTT_PASSWORD_FILE", pwFile.toString());

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals("s3cret", cfg.mqttPassword().reveal());
    }

    @Test
    void caCertFileIsReadAsPathNotContents(@TempDir Path tmp) throws Exception {
        Path cert = tmp.resolve("ca.pem");
        Files.writeString(cert, "-----BEGIN CERT-----\nX\n-----END CERT-----\n");

        Map<String, String> env = minimal();
        env.put("MQTT_CACERT_FILE", cert.toString());

        BrokerConfig cfg = ConfigLoader.load(env);

        // MQTT_CACERT_FILE stays as a path literal; the TLS setup reads the file later.
        assertEquals(cert.toString(), cfg.mqttCacertPath());
    }

    @Test
    void toStringDoesNotLeakSecrets(@TempDir Path tmp) throws Exception {
        Path pwFile = tmp.resolve("ldap.pw");
        Files.writeString(pwFile, "super-secret-ldap-pw");

        Map<String, String> env = minimal();
        env.put("MQTT_PASSWORD", "mqtt-secret-xyz");
        env.put("LDAP_PASSWORD_FILE", pwFile.toString());

        BrokerConfig cfg = ConfigLoader.load(env);

        String dump = cfg.toString();
        assertFalse(dump.contains("mqtt-secret-xyz"), "mqtt password leaked in toString");
        assertFalse(dump.contains("super-secret-ldap-pw"), "ldap password leaked in toString");
        assertTrue(dump.contains("***"), "secret mask missing from toString");
    }

    @Test
    void secretRevealReturnsOriginalValue() {
        Map<String, String> env = minimal();
        env.put("MQTT_PASSWORD", "plaintext");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals("plaintext", cfg.mqttPassword().reveal());
        assertTrue(cfg.mqttPassword().isPresent());
    }

    @Test
    void surroundingDoubleQuotesAreStripped() {
        Map<String, String> env = minimal();
        env.put("MQTT_SERVER", "\"mqtt.example.com\"");

        BrokerConfig cfg = ConfigLoader.load(env);

        assertEquals("mqtt.example.com", cfg.mqttServer());
    }
}
