package de.oberdorf_itc.acs.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import de.oberdorf_itc.acs.config.Secret;
import de.oberdorf_itc.acs.ldap.LdapException;
import de.oberdorf_itc.acs.ldap.LdapService;
import de.oberdorf_itc.acs.ldap.model.EntryPoint;
import de.oberdorf_itc.acs.ldap.model.Owner;
import de.oberdorf_itc.acs.ldap.model.Role;
import de.oberdorf_itc.acs.ldap.model.Rule;
import de.oberdorf_itc.acs.ldap.model.Transponder;
import de.oberdorf_itc.acs.model.StatusEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class AccessDecisionServiceTest {

    private static final String READER_IP = "10.1.1.10";
    private static final String UID = "AABBCCDD";

    private static final String CARD_USER_ID = "U000001";
    private static final String OWNER_CN = "Jane Doe";
    private static final String OWNER_BIRTHDAY = "19900101";
    private static final String TRANSPONDER_SECRET = "tr-secret-xyz";

    private LdapService ldap;
    private AccessDecisionService svc;
    private Clock clock;

    @BeforeEach
    void setUp() {
        ldap = Mockito.mock(LdapService.class);
        clock = Clock.fixed(
                LocalDateTime.of(2026, 12, 1, 10, 0).atZone(ZoneId.of("UTC")).toInstant(),
                ZoneId.of("UTC"));
        svc = new AccessDecisionService(ldap, new RuleEvaluator(clock), clock, true);

        // sensible, overridable default stubs
        when(ldap.findEntryPointByIp(anyString())).thenReturn(Optional.empty());
        when(ldap.findTransponderByUid(anyString())).thenReturn(Optional.empty());
        when(ldap.findOwnerByDn(anyString())).thenReturn(Optional.empty());
        when(ldap.findRoleByCn(anyString())).thenReturn(Optional.empty());
        when(ldap.findRuleByCn(anyString())).thenReturn(Optional.empty());
    }

    private static byte[] cardPayload(String userId, String cn, String birthday, String tid, String secret) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] bytes = md.digest(
                    (userId + "/" + cn + "/" + birthday + "/" + tid + "/" + secret)
                            .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return (userId + "," + sb).getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static EntryPoint entryPointWith(List<String> pairs) {
        return new EntryPoint("cn=door-main", "door-main", "Front door", pairs);
    }

    private static Transponder activeTransponder() {
        return new Transponder(
                "oitcTransponderID=" + UID, UID, true,
                "uid=jdoe,ou=users,dc=x", Secret.of(TRANSPONDER_SECRET));
    }

    private static Owner owner(List<String> uids, List<String> roles) {
        return new Owner(
                "uid=jdoe,ou=users,dc=x",
                uids,
                OWNER_CN,
                "Jane D.",
                OWNER_BIRTHDAY,
                roles);
    }

    private byte[] validPayload() {
        return cardPayload(CARD_USER_ID, OWNER_CN, OWNER_BIRTHDAY, UID, TRANSPONDER_SECRET);
    }

    private void wireHappyPath(List<String> rulePairs) {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(rulePairs)));
        when(ldap.findTransponderByUid(UID))
                .thenReturn(Optional.of(activeTransponder()));
        when(ldap.findOwnerByDn(any()))
                .thenReturn(Optional.of(owner(List.of("jdoe", CARD_USER_ID), List.of("staff"))));
        when(ldap.findRuleByCn("noLimit"))
                .thenReturn(Optional.of(new Rule("cn=noLimit", "noLimit", null, null, null, null, null)));
        when(ldap.findRoleByCn("staff"))
                .thenReturn(Optional.of(new Role("cn=staff", "staff", Boolean.TRUE)));
    }

    // ---- Step 1 ----------------------------------------------------------

    @Test
    void invalidReaderIpIsDenied() {
        AccessDecision d = svc.decide("bogus", UID, validPayload());
        assertFalse(d.granted());
        assertEquals(ReasonCode.INVALID_INPUT, d.reasonCode());
    }

    @Test
    void invalidUidIsDenied() {
        AccessDecision d = svc.decide(READER_IP, "short", validPayload());
        assertEquals(ReasonCode.INVALID_INPUT, d.reasonCode());
    }

    @Test
    void unparsableCardDataIsDenied() {
        AccessDecision d = svc.decide(READER_IP, UID, "garbage".getBytes(StandardCharsets.UTF_8));
        assertEquals(ReasonCode.INVALID_CARD_DATA, d.reasonCode());
    }

    // ---- Steps 2–4 --------------------------------------------------------

    @Test
    void unknownEntryPointIsDenied() {
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.UNKNOWN_ENTRY_POINT, d.reasonCode());
    }

    @Test
    void unknownTransponderIsDenied() {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(List.of("staff:noLimit"))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.UNKNOWN_TRANSPONDER, d.reasonCode());
    }

    @Test
    void inactiveTransponderIsDenied() {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(List.of("staff:noLimit"))));
        when(ldap.findTransponderByUid(UID))
                .thenReturn(Optional.of(new Transponder(
                        "x", UID, false, "uid=jdoe,ou=users,dc=x",
                        Secret.of(TRANSPONDER_SECRET))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.TRANSPONDER_INACTIVE, d.reasonCode());
    }

    // ---- Steps 5–6 --------------------------------------------------------

    @Test
    void transponderWithoutOwnerIsDenied() {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(List.of("staff:noLimit"))));
        when(ldap.findTransponderByUid(UID))
                .thenReturn(Optional.of(new Transponder(
                        "x", UID, true, null, Secret.of(TRANSPONDER_SECRET))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.NO_OWNER, d.reasonCode());
    }

    @Test
    void ownerLookupNotFoundIsDenied() {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(List.of("staff:noLimit"))));
        when(ldap.findTransponderByUid(UID))
                .thenReturn(Optional.of(activeTransponder()));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.OWNER_NOT_FOUND, d.reasonCode());
    }

    @Test
    void ownerDnOutsideUsersBaseIsDenied() {
        when(ldap.findEntryPointByIp(READER_IP))
                .thenReturn(Optional.of(entryPointWith(List.of("staff:noLimit"))));
        when(ldap.findTransponderByUid(UID))
                .thenReturn(Optional.of(activeTransponder()));
        when(ldap.findOwnerByDn(any()))
                .thenThrow(new LdapException("Owner DN is not below LDAP_BASEDN_USERS: ..."));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.OWNER_NOT_FOUND, d.reasonCode());
    }

    // ---- Step 7 -----------------------------------------------------------

    @Test
    void userIdMismatchIsDenied() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findOwnerByDn(any()))
                .thenReturn(Optional.of(owner(List.of("jdoe"), List.of("staff"))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.USER_ID_MISMATCH, d.reasonCode());
    }

    @Test
    void multiValuedUidMatchesAny() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findOwnerByDn(any()))
                .thenReturn(Optional.of(owner(
                        List.of("jdoe", "ignored", CARD_USER_ID),
                        List.of("staff"))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertTrue(d.granted(), () -> "reason=" + d.reasonCode());
    }

    // ---- Step 8 -----------------------------------------------------------

    @Test
    void missingCnTriggersDataIncomplete() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findOwnerByDn(any()))
                .thenReturn(Optional.of(new Owner(
                        "uid=jdoe,ou=users,dc=x", List.of("jdoe", CARD_USER_ID),
                        null, "Jane D.", OWNER_BIRTHDAY, List.of("staff"))));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.DATA_INCOMPLETE, d.reasonCode());
    }

    @Test
    void mismatchingHashIsDenied() {
        wireHappyPath(List.of("staff:noLimit"));
        // Build payload with the WRONG secret → hash won't match real secret.
        byte[] bad = cardPayload(CARD_USER_ID, OWNER_CN, OWNER_BIRTHDAY, UID, "wrong-secret");
        AccessDecision d = svc.decide(READER_IP, UID, bad);
        assertEquals(ReasonCode.HASH_MISMATCH, d.reasonCode());
    }

    // ---- Step 9 -----------------------------------------------------------

    @Test
    void userWithoutRoleIsDenied() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findOwnerByDn(any()))
                .thenReturn(Optional.of(owner(List.of("jdoe", CARD_USER_ID), List.of())));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.NO_ROLE, d.reasonCode());
    }

    // ---- Step 10 ----------------------------------------------------------

    @Test
    void noMatchingRoleProducesSpecificReason() {
        wireHappyPath(List.of("other:noLimit"));
        // owner has "staff", entry point only lists "other" — no candidate pair.
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertEquals(ReasonCode.NO_MATCHING_ROLE, d.reasonCode());
    }

    @Test
    void malformedPairEmitsWarningAndSkips() {
        wireHappyPath(List.of("malformed-no-colon", "staff:noLimit"));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted(), () -> "reason=" + d.reasonCode());
        assertTrue(d.statusEvents().stream()
                .anyMatch(e -> "rule-pair-malformed".equals(e.status())));
    }

    @Test
    void caseInsensitiveRoleMatch() {
        wireHappyPath(List.of("STAFF:noLimit"));
        AccessDecision d = svc.decide(READER_IP, UID, validPayload());
        assertTrue(d.granted());
    }

    // ---- Step 11 ----------------------------------------------------------

    @Test
    void grantedUsesSendMailFromRoleEntry() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findRoleByCn("staff"))
                .thenReturn(Optional.of(new Role("cn=staff", "staff", Boolean.FALSE)));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted());
        assertFalse(d.notification());
    }

    @Test
    void grantedFallsBackToDefaultWhenRoleAttributeAbsent() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findRoleByCn("staff"))
                .thenReturn(Optional.of(new Role("cn=staff", "staff", null)));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted());
        assertTrue(d.notification()); // default = true in this test
    }

    @Test
    void missingRoleEntryDoesNotBlockButEmitsWarning() {
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findRoleByCn("staff")).thenReturn(Optional.empty());

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted());
        assertTrue(d.notification()); // falls back to notificationDefault
        assertTrue(d.statusEvents().stream()
                .anyMatch(e -> "role-not-found".equals(e.status())));
    }

    @Test
    void missingRuleSkipsPairWithWarning() {
        wireHappyPath(List.of("staff:ghostRule", "staff:noLimit"));
        when(ldap.findRuleByCn("ghostRule")).thenReturn(Optional.empty());

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted(), () -> "reason=" + d.reasonCode());
        assertTrue(d.statusEvents().stream()
                .anyMatch(e -> "rule-not-found".equals(e.status())
                        && e.description().contains("ghostRule")));
    }

    @Test
    void ruleThatFailsFallsThroughToNextCandidate() {
        wireHappyPath(List.of("staff:denyAll", "staff:noLimit"));
        when(ldap.findRuleByCn("denyAll"))
                .thenReturn(Optional.of(new Rule(
                        "cn=denyAll", "denyAll",
                        "20000101-20001231", null, null, null, null)));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted());
    }

    @Test
    void firstPassingRuleWins() {
        wireHappyPath(List.of("staff:noLimit", "staff:denyAll"));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertTrue(d.granted());
        // The denyAll rule should never have been evaluated.
        Mockito.verify(ldap, Mockito.never()).findRuleByCn("denyAll");
    }

    @Test
    void allCandidatesFailProducesRuleLimitation() {
        wireHappyPath(List.of("staff:denyAll"));
        when(ldap.findRuleByCn("denyAll"))
                .thenReturn(Optional.of(new Rule(
                        "cn=denyAll", "denyAll",
                        "20000101-20001231", null, null, null, null)));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertFalse(d.granted());
        assertEquals(ReasonCode.RULE_LIMITATION, d.reasonCode());
    }

    // ---- fail-closed on LDAP errors ---------------------------------------

    @Test
    void ldapErrorDuringLookupResultsInInternalError() {
        when(ldap.findEntryPointByIp(READER_IP)).thenThrow(new LdapException("boom"));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertEquals(ReasonCode.INTERNAL_ERROR, d.reasonCode());
        assertFalse(d.granted());
    }

    @Test
    void grantedCarriesLocationAndIdentityFields() {
        wireHappyPath(List.of("staff:noLimit"));

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        assertEquals("Front door", d.entryPointLocation());
        assertEquals(UID, d.transponderUid());
        assertEquals(CARD_USER_ID, d.userId());
        assertEquals("uid=jdoe,ou=users,dc=x", d.userDn());
        assertEquals("Jane D.", d.userDisplayName());
    }

    @Test
    void statusEventsCarryWarningSeverity() {
        // one warning triggered via missing role lookup
        wireHappyPath(List.of("staff:noLimit"));
        when(ldap.findRoleByCn("staff")).thenReturn(Optional.empty());

        AccessDecision d = svc.decide(READER_IP, UID, validPayload());

        for (StatusEvent e : d.statusEvents()) {
            assertEquals(StatusEvent.SEVERITY_WARNING, e.severity());
        }
    }
}
