package de.oberdorf_itc.acs.mqtt;

import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;

/**
 * Hand-written JSON serialiser for the broker's MQTT payloads. No external
 * library is used so that the output stays byte-stable and matches the fixed
 * field order expected by downstream consumers.
 */
public final class JsonUtil {

    private JsonUtil() {}

    /**
     * Serialises an AccessEvent in the field order required by the
     * "Access message format when opening a door" schema.
     */
    public static String toJson(AccessEvent e) {
        return "{"
            + jsonStr("timestamp",            e.timestamp())           + ","
            + jsonStr("entrypoint_ip",        e.entrypoint_ip())       + ","
            + jsonStr("entrypoint_location",  e.entrypoint_location()) + ","
            + jsonStr("transponder_uid",      e.transponder_uid())     + ","
            + jsonStr("user_id",              e.user_id())             + ","
            + jsonStr("user_dn",              e.user_dn())             + ","
            + jsonStr("user_display_name",    e.user_display_name())   + ","
            + jsonStr("status",               e.status())              + ","
            + jsonBool("notification",        e.notification())
            + "}";
    }

    /**
     * Serialises a StatusEvent in the field order required by the
     * "ACS Server status" schema.
     */
    public static String toJson(StatusEvent e) {
        return "{"
            + jsonStr("timestamp",   e.timestamp())   + ","
            + jsonStr("severity",    e.severity())    + ","
            + jsonStr("status",      e.status())      + ","
            + jsonStr("description", e.description())
            + "}";
    }

    private static String jsonStr(String key, String value) {
        return "\"" + escape(key) + "\":\"" + escape(value) + "\"";
    }

    private static String jsonBool(String key, boolean value) {
        return "\"" + escape(key) + "\":" + value;
    }

    /**
     * Escapes a string so it can be embedded inside JSON double quotes.
     * Covers the quote, backslash, and every control character below 0x20
     * using backslash-u notation (as required by RFC 8259).
     */
    static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
