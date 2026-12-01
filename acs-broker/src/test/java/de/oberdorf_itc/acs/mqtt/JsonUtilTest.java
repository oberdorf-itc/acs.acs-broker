package de.oberdorf_itc.acs.mqtt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.oberdorf_itc.acs.model.AccessEvent;
import de.oberdorf_itc.acs.model.StatusEvent;
import org.junit.jupiter.api.Test;

class JsonUtilTest {

    @Test
    void accessEventFieldOrderMatchesSchema() {
        AccessEvent e = new AccessEvent(
                "2026-12-01T10:00:00Z",
                "10.0.0.5",
                "Front Door",
                "ABCDEF12",
                "U000001",
                "uid=U000001,ou=users,dc=example,dc=com",
                "Jane Doe",
                AccessEvent.STATUS_GRANTED,
                true);
        String json = JsonUtil.toJson(e);
        int tsIdx = json.indexOf("\"timestamp\"");
        int ipIdx = json.indexOf("\"entrypoint_ip\"");
        int statusIdx = json.indexOf("\"status\"");
        int notifIdx = json.indexOf("\"notification\"");
        assertTrue(tsIdx < ipIdx);
        assertTrue(ipIdx < statusIdx);
        assertTrue(statusIdx < notifIdx);
        assertTrue(json.endsWith("\"notification\":true}"));
    }

    @Test
    void statusEventSerialisesAllFields() {
        StatusEvent e = new StatusEvent("2026-12-01T10:00:00Z", "info", "connected", "reader back online");
        String json = JsonUtil.toJson(e);
        assertEquals(
                "{\"timestamp\":\"2026-12-01T10:00:00Z\","
                        + "\"severity\":\"info\","
                        + "\"status\":\"connected\","
                        + "\"description\":\"reader back online\"}",
                json);
    }

    @Test
    void escapeHandlesNull() {
        assertEquals("", JsonUtil.escape(null));
    }

    @Test
    void escapeHandlesQuoteAndBackslash() {
        assertEquals("a\\\"b\\\\c", JsonUtil.escape("a\"b\\c"));
    }

    @Test
    void escapeHandlesNamedControlChars() {
        assertEquals("\\b\\f\\n\\r\\t", JsonUtil.escape("\b\f\n\r\t"));
    }

    @Test
    void escapeHandlesOtherControlCharsAsUnicode() {
        String input = new String(new char[] {0x01, 'x', 0x1f, 'y'});
        assertEquals("\\u0001x\\u001fy", JsonUtil.escape(input));
    }

    @Test
    void escapeEmitsNulByteAsUnicodeEscape() {
        String input = new String(new char[] {'a', 0x00, 'b'});
        assertEquals("a\\u0000b", JsonUtil.escape(input));
    }

    @Test
    void escapeLeavesPrintableUnchanged() {
        assertEquals("Hello, world! {äöü}", JsonUtil.escape("Hello, world! {äöü}"));
    }
}
