package de.oberdorf_itc.acs.reader;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Normalises a raw hex UID produced by {@code TagItem.iddToHexString()} into
 * the canonical form used across the broker (uppercase, 8..20 hex chars).
 *
 * <p>The legacy writer stores DESFire card data using the UID with
 * reader-side byte order already applied; v3-design §4 keeps the reversal as a
 * configurable step (open item O1) so a hardware test can confirm whether it
 * is still required for the CPR50 under SDK 7.3.0.</p>
 */
public final class UidNormaliser {

    private static final Logger logger = LoggerFactory.getLogger(UidNormaliser.class);

    private static final Pattern HEX = Pattern.compile("^[0-9A-F]+$");
    private static final Pattern CANONICAL = Pattern.compile("^[0-9A-F]{8,20}$");

    private UidNormaliser() {}

    /**
     * @param raw            the hex string from the reader; may be {@code null}
     * @param reverseBytes   whether to swap byte order (pair-wise reverse)
     * @return the normalised UID, or {@link Optional#empty()} if {@code raw}
     *         is not valid even-length hex or the result is outside 8..20 chars
     */
    public static Optional<String> normalise(String raw, boolean reverseBytes) {
        if (raw == null || raw.isEmpty()) {
            logger.debug("UID rejected: empty");
            return Optional.empty();
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        if (!HEX.matcher(upper).matches() || (upper.length() % 2) != 0) {
            logger.debug("UID rejected: not even-length hex (length={})", upper.length());
            return Optional.empty();
        }
        String result = reverseBytes ? reverseBytes(upper) : upper;
        if (!CANONICAL.matcher(result).matches()) {
            logger.debug("UID rejected: {} hex chars, expected 8..20", result.length());
            return Optional.empty();
        }
        logger.trace("UID normalise: raw={}, reverseBytes={}, result={}", raw, reverseBytes, result);
        return Optional.of(result);
    }

    static String reverseBytes(String hex) {
        int byteCount = hex.length() / 2;
        StringBuilder sb = new StringBuilder(hex.length());
        for (int i = byteCount - 1; i >= 0; i--) {
            sb.append(hex, i * 2, i * 2 + 2);
        }
        return sb.toString();
    }
}
