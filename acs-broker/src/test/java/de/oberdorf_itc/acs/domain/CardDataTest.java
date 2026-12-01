package de.oberdorf_itc.acs.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CardDataTest {

    private static final String VALID_HASH = "aabbccddeeff00112233445566778899";

    private byte[] paddedUtf8(String payload, int totalLength) {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        byte[] padded = new byte[totalLength];
        System.arraycopy(bytes, 0, padded, 0, bytes.length);
        return padded;
    }

    @Test
    void parsesCanonicalPayload() {
        byte[] data = ("U000001," + VALID_HASH).getBytes(StandardCharsets.UTF_8);

        Optional<CardData> parsed = CardData.parse(data);

        assertTrue(parsed.isPresent());
        assertEquals("U000001", parsed.get().userId());
        assertEquals(VALID_HASH, parsed.get().hash());
    }

    @Test
    void stripsTrailingNullAndWhitespace() {
        byte[] padded = paddedUtf8("U000001," + VALID_HASH, 64);

        Optional<CardData> parsed = CardData.parse(padded);

        assertTrue(parsed.isPresent());
        assertEquals("U000001", parsed.get().userId());
        assertEquals(VALID_HASH, parsed.get().hash());
    }

    @Test
    void normalisesHashToLowercase() {
        byte[] data = ("U000001," + VALID_HASH.toUpperCase()).getBytes(StandardCharsets.UTF_8);

        Optional<CardData> parsed = CardData.parse(data);

        assertEquals(VALID_HASH, parsed.get().hash());
    }

    @Test
    void rejectsPayloadWithoutComma() {
        Optional<CardData> parsed =
                CardData.parse(("U000001" + VALID_HASH).getBytes(StandardCharsets.UTF_8));

        assertTrue(parsed.isEmpty());
    }

    @Test
    void rejectsEmptyUserId() {
        Optional<CardData> parsed =
                CardData.parse(("," + VALID_HASH).getBytes(StandardCharsets.UTF_8));

        assertTrue(parsed.isEmpty());
    }

    @Test
    void rejectsEmptyHash() {
        Optional<CardData> parsed = CardData.parse("U000001,".getBytes(StandardCharsets.UTF_8));

        assertTrue(parsed.isEmpty());
    }

    @Test
    void rejectsNonHexHash() {
        Optional<CardData> parsed =
                CardData.parse(("U000001," + "ZZZZ" + VALID_HASH.substring(4))
                        .getBytes(StandardCharsets.UTF_8));

        assertTrue(parsed.isEmpty());
    }

    @Test
    void rejectsHashOfWrongLength() {
        Optional<CardData> parsed = CardData.parse(
                ("U000001," + VALID_HASH.substring(0, 30)).getBytes(StandardCharsets.UTF_8));

        assertTrue(parsed.isEmpty());
    }

    @Test
    void rejectsEmptyAndNullInput() {
        assertTrue(CardData.parse(new byte[0]).isEmpty());
        assertTrue(CardData.parse(null).isEmpty());
    }

    @Test
    void splitsAtFirstComma() {
        // A userId with embedded commas would be malformed — but we split at the
        // first comma, so a hash containing trailing commas surfaces as a bad hash.
        byte[] data = ("U000001," + VALID_HASH + ",junk").getBytes(StandardCharsets.UTF_8);

        assertTrue(CardData.parse(data).isEmpty());
    }
}
