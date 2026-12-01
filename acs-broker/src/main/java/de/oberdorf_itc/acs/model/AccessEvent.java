package de.oberdorf_itc.acs.model;

/**
 * Represents an RFID access control event published to:
 *   [..]/entrypoints/&lt;reader-ip&gt;/access
 *
 * <p>JSON schema source: mqtt-message-reference.md
 * "Access message format when opening a door".</p>
 */
public record AccessEvent(
        String timestamp,
        String entrypoint_ip,
        String entrypoint_location,
        String transponder_uid,
        String user_id,
        String user_dn,
        String user_display_name,
        String status,
        boolean notification) {

    public static final String STATUS_GRANTED = "granted";
    public static final String STATUS_DENIED = "denied";
}
