package de.oberdorf_itc.acs.model;

/**
 * Represents a status / keep-alive event published to:
 *   [..]/entrypoints/&lt;reader-ip&gt;/status
 *
 * <p>JSON schema source: mqtt-message-reference.md "ACS Server status".</p>
 */
public record StatusEvent(
        String timestamp,
        String severity,
        String status,
        String description) {

    public static final String SEVERITY_INFO = "info";
    public static final String SEVERITY_WARNING = "warning";
    public static final String SEVERITY_ERROR = "error";
}
