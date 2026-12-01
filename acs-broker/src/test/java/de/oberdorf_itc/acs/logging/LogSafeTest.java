package de.oberdorf_itc.acs.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LogSafeTest {

    @Test
    void plainValueIsUnchanged() {
        assertEquals("jdoe", LogSafe.printable("jdoe"));
        assertEquals("null", LogSafe.printable(null));
    }

    @Test
    void controlCharactersAreEscaped() {
        assertEquals("a\\x0ab\\x0dc\\x00\\x7f", LogSafe.printable("a\nb\rc\0\u007f"));
    }

    @Test
    void longValuesAreTruncated() {
        String s = LogSafe.printable("x".repeat(500));
        assertTrue(s.startsWith("x".repeat(LogSafe.MAX_LENGTH)));
        assertTrue(s.endsWith("...(500 chars)"));
    }
}
