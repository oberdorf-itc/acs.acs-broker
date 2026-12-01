package de.oberdorf_itc.acs.domain;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;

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
 */
public record CardData(String userId, String hash) {

    private static final Pattern MD5_HEX = Pattern.compile("^[0-9a-fA-F]{32}$");

    public static Optional<CardData> parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return Optional.empty();
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        String trimmed = stripPadding(decoded);
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        int comma = trimmed.indexOf(',');
        if (comma <= 0 || comma == trimmed.length() - 1) {
            return Optional.empty();
        }
        String userId = trimmed.substring(0, comma);
        String hash = trimmed.substring(comma + 1);
        if (userId.isEmpty() || hash.isEmpty()) {
            return Optional.empty();
        }
        if (!MD5_HEX.matcher(hash).matches()) {
            return Optional.empty();
        }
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
