package de.oberdorf_itc.acs.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Verifies the card's MD5 hash against the LDAP-side source data (v3-design §4).
 *
 * <p>The hash is recomputed over {@code userId + "/" + cn + "/" + birthday + "/"
 * + transponderId + "/" + transponderSecret} with UTF-8 encoding and compared
 * via {@link MessageDigest#isEqual(byte[], byte[])} (constant time).</p>
 *
 * <p>Nothing in this class may be logged: neither the inputs nor the recomputed
 * hash leave the method.</p>
 */
public final class HashVerifier {

    private HashVerifier() {}

    public static boolean verify(
            String userId,
            String cn,
            String birthday,
            String transponderId,
            String transponderSecret,
            String cardHashLowerHex) {

        String input = userId + "/" + cn + "/" + birthday + "/" + transponderId + "/" + transponderSecret;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] computed = md.digest(input.getBytes(StandardCharsets.UTF_8));
            byte[] expected = fromHex(cardHashLowerHex);
            return MessageDigest.isEqual(expected, computed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }

    private static byte[] fromHex(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) {
            // Caller guarantees a 32-char MD5, but refuse to decode odd-length
            // strings so a corrupt input cannot slip through as "equal".
            return new byte[0];
        }
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                return new byte[0];
            }
            out[i / 2] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
