package de.oberdorf_itc.acs.config;

import java.util.regex.Pattern;

/**
 * Settings for the reader host-mode initialization at broker startup
 * (v3-design D13): connect to every reader assigned to this broker via
 * {@code oitcACSBrokerID}, read the reader info ([0x66]) and send a CPU reset
 * ([0x63]) before the notification listener starts.
 *
 * @param brokerId        {@code ACS_BROKER_ID}; {@code null} disables the
 *                        initialization completely
 * @param cpuReset        {@code FEIG_READER_RESET_ON_STARTUP}; {@code false}
 *                        only reads the reader info
 * @param timeoutSeconds  {@code FEIG_READER_HOST_TIMEOUT_SECONDS}; TCP connect
 *                        and receive timeout per reader command
 */
public record ReaderInitConfig(String brokerId, boolean cpuReset, int timeoutSeconds) {

    /** Allowed broker ID format; also keeps the value safe for logs and filters. */
    public static final Pattern BROKER_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    public static final int DEFAULT_TIMEOUT_SECONDS = 5;

    /** Initialization switched off (no {@code ACS_BROKER_ID}). */
    public static final ReaderInitConfig DISABLED =
            new ReaderInitConfig(null, true, DEFAULT_TIMEOUT_SECONDS);

    public ReaderInitConfig {
        if (brokerId != null && !BROKER_ID.matcher(brokerId).matches()) {
            throw new IllegalArgumentException("Invalid broker ID: must match " + BROKER_ID.pattern());
        }
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("timeoutSeconds must be > 0");
        }
    }

    /** @return {@code true} if a broker ID is configured. */
    public boolean enabled() {
        return brokerId != null;
    }
}
