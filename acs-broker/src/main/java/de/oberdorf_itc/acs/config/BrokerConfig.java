package de.oberdorf_itc.acs.config;

/**
 * Typed, immutable snapshot of broker configuration. See v3-design §8 for the
 * list of environment variables and defaults.
 *
 * <p>Secret-bearing values ({@code mqttPassword}, {@code ldapPassword}) are
 * wrapped in {@link Secret} so the record's generated {@link #toString()} never
 * leaks their contents.</p>
 */
public record BrokerConfig(
        String feigListenerAddr,
        int feigListenerPort,
        boolean feigTcpKeepalive,
        boolean feigNotifyAck,
        int feigBrmQueueMax,
        boolean feigUidReverseBytes,
        int feigKeepaliveTimeoutSeconds,
        int feigKeepaliveSummaryIntervalSeconds,
        FeigSdkTrace feigSdkTrace,
        boolean feigProtocolLog,
        ReaderInitConfig readerInit,

        String mqttServer,
        int mqttPort,
        boolean mqttTls,
        String mqttCacertPath,
        boolean mqttTlsInsecure,
        String mqttClientId,
        String mqttUsername,
        Secret mqttPassword,
        int mqttQos,
        boolean mqttRetain,
        String mqttTopicPrefix,

        String ldapServer,
        int ldapPort,
        boolean ldapTls,
        String ldapCacertPath,
        String ldapUserDn,
        Secret ldapPassword,
        int ldapConnectionPoolSize,
        int ldapConnectTimeoutSeconds,
        int ldapResponseTimeoutSeconds,
        String ldapBaseDnEntryPoints,
        String ldapBaseDnTransponders,
        String ldapBaseDnUsers,
        String ldapBaseDnAccessRoles,
        String ldapBaseDnAccessRules,

        boolean acsNotificationDefault,

        String prometheusListenerAddr,
        int prometheusListenerPort,

        String tz,
        String logLevel,
        String tmpDir
) {
}
