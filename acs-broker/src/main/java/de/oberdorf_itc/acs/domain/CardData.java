package de.oberdorf_itc.acs.domain;

import de.oberdorf_itc.acs.logging.LogSafe;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parsed card payload per v3-design §4.
 *
 * <p>The card stores {@code userID + "," + MD5(userID + "/" + userName + "/" +
 * birthday + "/" + TID + "/" + transponderSecret)}. After stripping trailing
 * {@code 0x00}/whitespace padding the string must consist of exactly two
 * non-empty parts, the second of which must be a 32-character lowercase MD5
 * hex digest.</p>
 *
 * <p>The hash is normalised to lowercase so that downstream constant-time
 * comparison is case-independent without allocating twice.</p>
 *
 * <p>Logging only describes the <em>structure</em> of the payload (lengths,
 * separator position). The hash itself is never logged (v3-design §9).</p>
 */
public record CardData(String userId, String hash) {

    private static final Logger logger = LoggerFactory.getLogger(CardData.class);

    private static final Pattern MD5_HEX = Pattern.compile("^[0-9a-fA-F]{32}$");

    public static Optional<CardData> parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            logger.debug("Card data rejected: no data blocks delivered");
            return Optional.empty();
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        String trimmed = stripPadding(decoded);
        logger.trace("Card data: {} raw bytes, {} chars after stripping padding", bytes.length, trimmed.length());
        if (trimmed.isEmpty()) {
            logger.debug("Card data rejected: only padding (0x00/whitespace) in {} bytes", bytes.length);
            return Optional.empty();
        }
        int comma = trimmed.indexOf(',');
        if (comma <= 0 || comma == trimmed.length() - 1) {
            logger.debug("Card data rejected: expected '<user_id>,<md5>' but separator position is {} of {} chars",
                    comma, trimmed.length());
            return Optional.empty();
        }
        String userId = trimmed.substring(0, comma);
        String hash = trimmed.substring(comma + 1);
        if (userId.isEmpty() || hash.isEmpty()) {
            logger.debug("Card data rejected: empty user_id or hash part");
            return Optional.empty();
        }
        if (!MD5_HEX.matcher(hash).matches()) {
            logger.debug("Card data rejected: hash part is not 32 hex chars (length={}, user_id={})",
                    hash.length(), LogSafe.printable(userId));
            return Optional.empty();
        }
        logger.debug("Card data parsed: user_id={}", LogSafe.printable(userId));
        return Optional.of(new CardData(userId, hash.toLowerCase()));
    }

    private static String stripPadding(String s) {
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '\0' || Character.isWhitespace(c)) {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }
}
