package de.oberdorf_itc.acs.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class UidNormaliserTest {

    @Test
    void uppercasesLowercaseHex() {
        Optional<String> out = UidNormaliser.normalise("aabbccdd", false);

        assertEquals("AABBCCDD", out.orElseThrow());
    }

    @Test
    void reversesByteOrderWhenRequested() {
        Optional<String> out = UidNormaliser.normalise("11223344", true);

        // byte reversal of 11 22 33 44 → 44 33 22 11
        assertEquals("44332211", out.orElseThrow());
    }

    @Test
    void doesNotReverseWhenFlagOff() {
        Optional<String> out = UidNormaliser.normalise("11223344", false);

        assertEquals("11223344", out.orElseThrow());
    }

    @Test
    void acceptsBoundaryLengths() {
        // 8 chars (4 bytes) — minimum
        assertEquals("AABBCCDD", UidNormaliser.normalise("aabbccdd", false).orElseThrow());
        // 20 chars (10 bytes) — maximum
        String ten = "AABBCCDDEEFF00112233";
        assertEquals(ten, UidNormaliser.normalise(ten, false).orElseThrow());
    }

    @Test
    void rejectsTooShortHex() {
        assertTrue(UidNormaliser.normalise("AABBCC", false).isEmpty()); // 6 chars
    }

    @Test
    void rejectsTooLongHex() {
        assertTrue(UidNormaliser.normalise("AABBCCDDEEFF001122334455", false).isEmpty()); // 24 chars
    }

    @Test
    void rejectsOddLengthHex() {
        assertTrue(UidNormaliser.normalise("AABBC", false).isEmpty());
    }

    @Test
    void rejectsNonHexChars() {
        assertTrue(UidNormaliser.normalise("AABBCCZZ", false).isEmpty());
    }

    @Test
    void rejectsNullAndEmpty() {
        assertTrue(UidNormaliser.normalise(null, false).isEmpty());
        assertTrue(UidNormaliser.normalise("", false).isEmpty());
    }

    @Test
    void reverseBytesIsStableRoundTrip() {
        // reversing twice gives back the original
        String uid = "AABBCCDDEEFF";
        String once = UidNormaliser.reverseBytes(uid);
        String twice = UidNormaliser.reverseBytes(once);
        assertEquals(uid, twice);
    }
}
