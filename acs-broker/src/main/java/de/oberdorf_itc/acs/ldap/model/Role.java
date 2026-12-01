package de.oberdorf_itc.acs.ldap.model;

/**
 * Role object as stored in LDAP ({@code organizationalRole} +
 * {@code oitcACSRoleExtension}). Design §5.
 *
 * @param sendMailNotification {@code null} if the attribute is absent — the
 *                             caller then has to apply {@code ACS_NOTIFICATION_DEFAULT}
 *                             per D8.
 */
public record Role(
        String dn,
        String cn,
        Boolean sendMailNotification) {
}
