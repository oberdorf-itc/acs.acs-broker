package de.oberdorf_itc.acs.logging;

/**
 * Makes untrusted values (e.g. data read from a card) safe to embed in a log
 * line: control characters are escaped so a value cannot forge additional log
 * lines, and overly long values are truncated.
 */
public final class LogSafe {

    static final int MAX_LENGTH = 128;

    private LogSafe() {}

    public static String printable(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), MAX_LENGTH) + 8);
        for (int i = 0; i < value.length(); i++) {
            if (sb.length() >= MAX_LENGTH) {
                sb.append("...(").append(value.length()).append(" chars)");
                break;
            }
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                sb.append(String.format("\\x%02x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
