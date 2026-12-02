package de.oberdorf_itc.acs.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a {@link BrokerConfig} from an injected environment map.
 *
 * <p>The loader is stateless and takes the environment as input, so it can be
 * driven from unit tests without touching the real process environment. Values
 * ending in {@code _FILE} (e.g. {@code MQTT_PASSWORD_FILE}) are resolved by
 * reading the referenced file, allowing Docker secret delivery.</p>
 */
public final class ConfigLoader {

    private static final Logger logger = LoggerFactory.getLogger(ConfigLoader.class);

    private ConfigLoader() {}

    public static BrokerConfig fromSystemEnv() {
        return load(System.getenv());
    }

    public static BrokerConfig load(Map<String, String> env) {
        Source src = new Source(env);

        List<String> missing = new ArrayList<>();

        String mqttTopicPrefix = src.requireString("MQTT_TOPIC_PREFIX", missing);
        String ldapUserDn = src.requireString("LDAP_USERDN", missing);
        Secret ldapPassword = src.requireSecret("LDAP_PASSWORD", missing);
        String baseEntryPoints = src.requireString("LDAP_BASEDN_ENTRY_POINTS", missing);
        String baseTransponders = src.requireString("LDAP_BASEDN_TRANSPONDERS", missing);
        String baseUsers = src.requireString("LDAP_BASEDN_USERS", missing);
        String baseRoles = src.requireString("LDAP_BASEDN_ACCESS_ROLES", missing);
        String baseRules = src.requireString("LDAP_BASEDN_ACCESS_RULES", missing);

        if (!missing.isEmpty()) {
            throw new ConfigException("Missing required environment variables: " + String.join(", ", missing));
        }

        String brokerId = src.stringOr("ACS_BROKER_ID", null);
        if (brokerId != null && !ReaderInitConfig.BROKER_ID.matcher(brokerId).matches()) {
            throw new ConfigException("ACS_BROKER_ID is invalid: must match " + ReaderInitConfig.BROKER_ID.pattern());
        }
        int hostTimeout = src.intOr("FEIG_READER_HOST_TIMEOUT_SECONDS", ReaderInitConfig.DEFAULT_TIMEOUT_SECONDS);
        if (hostTimeout <= 0) {
            logger.warn("FEIG_READER_HOST_TIMEOUT_SECONDS must be > 0 ({}), using default {}",
                    hostTimeout, ReaderInitConfig.DEFAULT_TIMEOUT_SECONDS);
            hostTimeout = ReaderInitConfig.DEFAULT_TIMEOUT_SECONDS;
        }
        ReaderInitConfig readerInit = new ReaderInitConfig(
                brokerId,
                src.booleanOr("FEIG_READER_RESET_ON_STARTUP", true),
                hostTimeout);

        return new BrokerConfig(
                src.stringOr("FEIG_LISTENER_ADDR", "0.0.0.0"),
                src.intOr("FEIG_LISTENER_PORT", 10005),
                src.booleanOr("FEIG_TCP_KEEPALIVE", true),
                src.booleanOr("FEIG_NOTIFY_ACK", true),
                src.intOr("FEIG_BRM_QUEUE_MAX", 255),
                src.booleanOr("FEIG_UID_REVERSE_BYTES", true),
                src.intOr("FEIG_KEEPALIVE_TIMEOUT_SECONDS", 120),
                src.intOr("FEIG_KEEPALIVE_SUMMARY_INTERVAL_SECONDS", 300),
                FeigSdkTrace.parse(
                        src.stringOr("FEIG_SDK_TRACE", null),
                        src.stringOr("FEIG_SDK_TRACE_PATH", null),
                        token -> logger.warn("FEIG_SDK_TRACE: ignoring unknown option '{}'", token)),
                src.booleanOr("FEIG_PROTOCOL_LOG", false),
                readerInit,

                src.stringOr("MQTT_SERVER", "localhost"),
                src.intOr("MQTT_PORT", 1883),
                src.booleanOr("MQTT_TLS", false),
                src.stringOr("MQTT_CACERT_FILE", null),
                src.booleanOr("MQTT_TLS_INSECURE", false),
                src.stringOr("MQTT_CLIENT_ID", null),
                src.stringOr("MQTT_USERNAME", null),
                src.secretOr("MQTT_PASSWORD"),
                src.intOr("MQTT_QOS", 1),
                src.booleanOr("MQTT_RETAIN", false),
                mqttTopicPrefix,

                src.stringOr("LDAP_SERVER", "localhost"),
                src.intOr("LDAP_PORT", 389),
                src.booleanOr("LDAP_TLS", false),
                src.stringOr("LDAP_CACERT_FILE", null),
                ldapUserDn,
                ldapPassword,
                src.intOr("LDAP_CONNECTION_POOL_SIZE", 4),
                src.intOr("LDAP_CONNECT_TIMEOUT_SECONDS", 5),
                src.intOr("LDAP_RESPONSE_TIMEOUT_SECONDS", 10),
                baseEntryPoints,
                baseTransponders,
                baseUsers,
                baseRoles,
                baseRules,

                src.booleanOr("ACS_NOTIFICATION_DEFAULT", true),

                src.stringOr("PROMETHEUS_LISTENER_ADDR", "0.0.0.0"),
                src.intOr("PROMETHEUS_LISTENER_PORT", 8080),

                src.stringOr("TZ", "UTC"),
                src.stringOr("LOG_LEVEL", "info"),
                src.stringOr("TMPDIR", System.getProperty("java.io.tmpdir", "/tmp"))
        );
    }

    private static final class Source {
        private final Map<String, String> env;

        Source(Map<String, String> env) {
            this.env = env;
        }

        String raw(String key) {
            String v = env.get(key);
            if (v == null) {
                return null;
            }
            v = v.trim();
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                v = v.substring(1, v.length() - 1);
            }
            return v.isEmpty() ? null : v;
        }

        String fileContents(String key) {
            String path = raw(key);
            if (path == null) {
                return null;
            }
            try {
                return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                logger.warn("Cannot read secret file for {}: {}", key, e.getMessage());
                return null;
            }
        }

        String stringOr(String key, String fallback) {
            String v = raw(key);
            return v != null ? v : fallback;
        }

        Integer intOr(String key, int fallback) {
            String v = raw(key);
            if (v == null) {
                return fallback;
            }
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                logger.warn("Environment variable {} is not a valid int ({}), using default {}", key, v, fallback);
                return fallback;
            }
        }

        boolean booleanOr(String key, boolean fallback) {
            String v = raw(key);
            if (v == null) {
                return fallback;
            }
            if (v.equalsIgnoreCase("true")) return true;
            if (v.equalsIgnoreCase("false")) return false;
            logger.warn("Environment variable {} is not a valid boolean ({}), using default {}", key, v, fallback);
            return fallback;
        }

        Secret secretOr(String key) {
            String fileKey = key + "_FILE";
            if (env.containsKey(fileKey)) {
                String v = fileContents(fileKey);
                if (v != null) {
                    return Secret.of(v);
                }
            }
            return Secret.of(raw(key));
        }

        String requireString(String key, List<String> missing) {
            String v = stringOr(key, null);
            if (v == null) {
                missing.add(key);
            }
            return v;
        }

        Secret requireSecret(String key, List<String> missing) {
            Secret s = secretOr(key);
            if (!s.isPresent()) {
                missing.add(key);
            }
            return s;
        }
    }

    public static final class ConfigException extends RuntimeException {
        public ConfigException(String message) {
            super(message);
        }
    }
}
