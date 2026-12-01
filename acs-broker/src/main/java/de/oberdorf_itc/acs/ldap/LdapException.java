package de.oberdorf_itc.acs.ldap;

/**
 * Raised by {@link LdapService} when a lookup fails in a way that must trigger
 * the broker's fail-closed behaviour (D9 in v3-design): ambiguous results,
 * malformed input, transport errors, or unreadable owner entries.
 *
 * <p>Deliberately unchecked so that call sites stay terse and mirror the "any
 * error → denied" policy.</p>
 */
public class LdapException extends RuntimeException {

    public LdapException(String message) {
        super(message);
    }

    public LdapException(String message, Throwable cause) {
        super(message, cause);
    }
}
