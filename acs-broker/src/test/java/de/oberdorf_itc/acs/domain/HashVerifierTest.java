package de.oberdorf_itc.acs.domain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.junit.jupiter.api.Test;

class HashVerifierTest {

    private static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void verifiesMatchingHash() {
        String userId = "U000001";
        String cn = "Jane Doe";
        String birthday = "19900101";
        String tid = "AABBCCDD";
        String secret = "tr-secret-xyz";
        String hash = md5Hex(userId + "/" + cn + "/" + birthday + "/" + tid + "/" + secret);

        assertTrue(HashVerifier.verify(userId, cn, birthday, tid, secret, hash));
    }

    @Test
    void rejectsAlteredSecret() {
        String userId = "U000001";
        String cn = "Jane Doe";
        String birthday = "19900101";
        String tid = "AABBCCDD";
        String hash = md5Hex(userId + "/" + cn + "/" + birthday + "/" + tid + "/" + "real");

        assertFalse(HashVerifier.verify(userId, cn, birthday, tid, "fake", hash));
    }

    @Test
    void rejectsAlteredUserId() {
        String hash = md5Hex("U000001/Jane Doe/19900101/AABBCCDD/sec");

        assertFalse(HashVerifier.verify("OTHER", "Jane Doe", "19900101", "AABBCCDD", "sec", hash));
    }

    @Test
    void rejectsMalformedHexInput() {
        // Even if the recomputed digest is valid, hex of odd length can never match.
        assertFalse(HashVerifier.verify("u", "c", "b", "t", "s", "abc"));
    }

    @Test
    void rejectsNonHexCharacters() {
        assertFalse(HashVerifier.verify("u", "c", "b", "t", "s",
                "ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ"));
    }
}
