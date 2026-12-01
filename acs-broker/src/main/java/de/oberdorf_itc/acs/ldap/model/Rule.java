package de.oberdorf_itc.acs.ldap.model;

/**
 * Access rule as stored in LDAP ({@code oitcACSAccessLimitation}). Design §6.
 *
 * <p>Any attribute may be absent: an unset attribute means "no limitation" for
 * that dimension. An unparsable attribute value is rejected by the rule
 * evaluator (fail closed).</p>
 */
public record Rule(
        String dn,
        String cn,
        String dateFrame,
        String timeFrame,
        String weekday,
        Integer weekNumberDivisor,
        Integer weekNumberOffset) {
}
