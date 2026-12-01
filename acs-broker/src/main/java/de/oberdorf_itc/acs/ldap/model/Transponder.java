package de.oberdorf_itc.acs.ldap.model;

import de.oberdorf_itc.acs.config.Secret;

/**
 * Transponder object as stored in LDAP ({@code oitcTransponder} +
 * {@code oitcACSTransponderExtension}). Design §5.
 *
 * <p>The random secret is wrapped in a {@link Secret} so that it is never
 * exposed by {@link #toString()}.</p>
 */
public record Transponder(
        String dn,
        String transponderId,
        boolean active,
        String ownerDn,
        Secret randomSecret) {
}
