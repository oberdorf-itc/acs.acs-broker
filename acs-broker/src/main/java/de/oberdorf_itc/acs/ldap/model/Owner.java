package de.oberdorf_itc.acs.ldap.model;

import java.util.List;

/**
 * Transponder owner (user) as stored in LDAP ({@code inetOrgPerson} +
 * {@code oitcACSUserExtension}). Design §5.
 *
 * @param dn            owner DN (verified to live below {@code LDAP_BASEDN_USERS})
 * @param uids          all {@code uid} values (multi-valued; the card's
 *                      {@code user_id} must match any of them, D4)
 * @param cn            {@code cn} attribute
 * @param displayName   optional {@code displayName}; falls back to {@code cn}
 *                      at render time
 * @param birthday      {@code oitcBirthday} in {@code yyyyMMdd} form
 * @param roleNames     multi-valued {@code oitcACSRoleName}
 */
public record Owner(
        String dn,
        List<String> uids,
        String cn,
        String displayName,
        String birthday,
        List<String> roleNames) {

    public Owner {
        uids = uids == null ? List.of() : List.copyOf(uids);
        roleNames = roleNames == null ? List.of() : List.copyOf(roleNames);
    }

    /** @return {@link #displayName()} if non-blank, otherwise {@link #cn()}. */
    public String displayNameOrCn() {
        return displayName != null && !displayName.isBlank() ? displayName : cn;
    }
}
