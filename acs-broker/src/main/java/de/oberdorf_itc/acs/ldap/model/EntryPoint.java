package de.oberdorf_itc.acs.ldap.model;

import java.util.List;

/**
 * Entry point object as stored in LDAP (an {@code ipHost} with the
 * {@code oitcACSAccessPointExtension} auxiliary class). Design §5.
 *
 * @param dn            full DN of the entry
 * @param cn            {@code cn} attribute (identity label)
 * @param location      {@code l} attribute; may be {@code null}
 * @param rulePairs     multi-valued {@code oitcACSAccesPointRules} (raw
 *                      {@code <role>:<rule>} strings, evaluation order matches
 *                      attribute order)
 */
public record EntryPoint(
        String dn,
        String cn,
        String location,
        List<String> rulePairs) {

    public EntryPoint {
        rulePairs = rulePairs == null ? List.of() : List.copyOf(rulePairs);
    }

    /** @return {@link #location()} if present, otherwise {@link #cn()}. */
    public String locationOrCn() {
        return location != null && !location.isBlank() ? location : cn;
    }
}
