package de.oberdorf_itc.acs.domain;

import de.oberdorf_itc.acs.ldap.LdapException;
import de.oberdorf_itc.acs.ldap.LdapService;
import de.oberdorf_itc.acs.ldap.model.EntryPoint;
import de.oberdorf_itc.acs.ldap.model.Owner;
import de.oberdorf_itc.acs.ldap.model.Role;
import de.oberdorf_itc.acs.ldap.model.Rule;
import de.oberdorf_itc.acs.ldap.model.Transponder;
import de.oberdorf_itc.acs.logging.LogSafe;
import de.oberdorf_itc.acs.model.StatusEvent;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Implements the 11-step access decision pipeline from v3-design §6.
 *
 * <p>The service is stateless apart from its collaborators. Every call
 * produces an {@link AccessDecision}; errors at any step short-circuit to a
 * {@code denied} outcome with the matching {@link ReasonCode} (fail closed,
 * D9).</p>
 */
public class AccessDecisionService {

    private static final Logger logger = LoggerFactory.getLogger(AccessDecisionService.class);

    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern UID = Pattern.compile("^[0-9A-F]{8,20}$");

    private final LdapService ldap;
    private final RuleEvaluator ruleEvaluator;
    private final Clock clock;
    private final boolean notificationDefault;

    public AccessDecisionService(LdapService ldap, RuleEvaluator ruleEvaluator, Clock clock,
                                 boolean notificationDefault) {
        this.ldap = ldap;
        this.ruleEvaluator = ruleEvaluator;
        this.clock = clock;
        this.notificationDefault = notificationDefault;
    }

    public AccessDecision decide(String readerIp, String transponderUid, byte[] cardBytes) {
        List<StatusEvent> warnings = new ArrayList<>();
        logger.debug("Access decision started: reader={}, UID={}, card data={} bytes",
                readerIp, transponderUid, cardBytes == null ? 0 : cardBytes.length);

        // ---- Step 1: input validation -----------------------------------
        if (readerIp == null || !IPV4.matcher(readerIp).matches()) {
            warnings.add(warn("invalid-input", "reader IP is not a valid IPv4 address"));
            return deny(ReasonCode.INVALID_INPUT, null, transponderUid, null, null, null, warnings);
        }
        if (transponderUid == null || !UID.matcher(transponderUid).matches()) {
            warnings.add(warn("invalid-input", "transponder UID is not uppercase hex of length 8..20"));
            return deny(ReasonCode.INVALID_INPUT, null, transponderUid, null, null, null, warnings);
        }
        Optional<CardData> cardOpt = CardData.parse(cardBytes);
        if (cardOpt.isEmpty()) {
            warnings.add(warn("invalid-card-data", "card payload could not be parsed"));
            return deny(ReasonCode.INVALID_CARD_DATA, null, transponderUid, null, null, null, warnings);
        }
        CardData card = cardOpt.get();

        try {
            // ---- Step 2: entry point lookup -----------------------------
            Optional<EntryPoint> epOpt = ldap.findEntryPointByIp(readerIp);
            if (epOpt.isEmpty()) {
                logger.debug("No entry point (ipHost + oitcACSEntryPointExtension) with ipHostNumber={}", readerIp);
                warnings.add(warn("unknown-entry-point", "no entry point for IP " + readerIp));
                return deny(ReasonCode.UNKNOWN_ENTRY_POINT, null,
                        transponderUid, card.userId(), null, null, warnings);
            }
            EntryPoint ep = epOpt.get();
            String location = ep.locationOrCn();
            logger.debug("Entry point: dn={}, location={}, rule pairs={}", ep.dn(), location, ep.rulePairs());

            // ---- Step 3: transponder lookup ------------------------------
            Optional<Transponder> trOpt = ldap.findTransponderByUid(transponderUid);
            if (trOpt.isEmpty()) {
                logger.debug("No transponder with oitcTransponderID={}", transponderUid);
                return deny(ReasonCode.UNKNOWN_TRANSPONDER, location,
                        transponderUid, card.userId(), null, null, warnings);
            }
            Transponder tr = trOpt.get();
            logger.debug("Transponder: dn={}, active={}, ownerDn={}, secret present={}",
                    tr.dn(), tr.active(), tr.ownerDn(), tr.randomSecret().isPresent());

            // ---- Step 4: transponder active -----------------------------
            if (!tr.active()) {
                return deny(ReasonCode.TRANSPONDER_INACTIVE, location,
                        transponderUid, card.userId(), null, null, warnings);
            }

            // ---- Step 5: owner DN set + below users base ----------------
            if (tr.ownerDn() == null || tr.ownerDn().isBlank()) {
                warnings.add(warn("no-owner", "transponder " + transponderUid + " has no owner DN"));
                return deny(ReasonCode.NO_OWNER, location,
                        transponderUid, card.userId(), null, null, warnings);
            }

            // ---- Step 6: owner entry readable ---------------------------
            Optional<Owner> ownerOpt;
            try {
                ownerOpt = ldap.findOwnerByDn(tr.ownerDn());
            } catch (LdapException e) {
                warnings.add(warn("owner-not-found", "owner DN rejected: " + e.getMessage()));
                return deny(ReasonCode.OWNER_NOT_FOUND, location,
                        transponderUid, card.userId(), tr.ownerDn(), null, warnings);
            }
            if (ownerOpt.isEmpty()) {
                warnings.add(warn("owner-not-found", "owner entry not found: " + tr.ownerDn()));
                return deny(ReasonCode.OWNER_NOT_FOUND, location,
                        transponderUid, card.userId(), tr.ownerDn(), null, warnings);
            }
            Owner owner = ownerOpt.get();
            // cn and birthday are hash inputs: log presence only (v3-design §9).
            logger.debug("Owner: dn={}, uids={}, displayName={}, roles={}, cn present={}, birthday present={}",
                    owner.dn(), owner.uids(), owner.displayName(), owner.roleNames(),
                    owner.cn() != null, owner.birthday() != null);

            // ---- Step 7: card user_id ∈ owner uids ----------------------
            if (!owner.uids().contains(card.userId())) {
                logger.debug("Card user_id '{}' is not one of the owner's uids {}",
                        LogSafe.printable(card.userId()), owner.uids());
                return deny(ReasonCode.USER_ID_MISMATCH, location,
                        transponderUid, card.userId(), owner.dn(), owner.displayNameOrCn(), warnings);
            }

            // ---- Step 8: required hash fields + hash match ---------------
            if (owner.cn() == null || owner.birthday() == null
                    || !tr.randomSecret().isPresent()) {
                warnings.add(warn("data-incomplete",
                        "owner cn/birthday or transponder secret missing for " + transponderUid));
                return deny(ReasonCode.DATA_INCOMPLETE, location,
                        transponderUid, card.userId(), owner.dn(), owner.displayNameOrCn(), warnings);
            }
            boolean hashOk = HashVerifier.verify(
                    card.userId(),
                    owner.cn(),
                    owner.birthday(),
                    tr.transponderId(),
                    tr.randomSecret().reveal(),
                    card.hash());
            logger.debug("Card hash verification: {}", hashOk ? "match" : "MISMATCH");
            if (!hashOk) {
                return deny(ReasonCode.HASH_MISMATCH, location,
                        transponderUid, card.userId(), owner.dn(), owner.displayNameOrCn(), warnings);
            }

            // ---- Step 9: user has ≥ 1 role ------------------------------
            if (owner.roleNames().isEmpty()) {
                return deny(ReasonCode.NO_ROLE, location,
                        transponderUid, card.userId(), owner.dn(), owner.displayNameOrCn(), warnings);
            }

            // ---- Steps 10 + 11: candidate pairs + rule evaluation --------
            return evaluatePairs(ep, tr, owner, card, location, warnings);

        } catch (LdapException e) {
            logger.warn("LDAP error during access decision: {}", e.getMessage());
            warnings.add(warn("internal-error", "LDAP error: " + e.getMessage()));
            return deny(ReasonCode.INTERNAL_ERROR, null,
                    transponderUid, card.userId(), null, null, warnings);
        }
    }

    private AccessDecision evaluatePairs(EntryPoint ep, Transponder tr, Owner owner, CardData card,
                                         String location, List<StatusEvent> warnings) {
        boolean hadCandidate = false;
        for (String rawPair : ep.rulePairs()) {
            int sep = rawPair.indexOf(':');
            if (sep <= 0 || sep == rawPair.length() - 1) {
                warnings.add(warn("rule-pair-malformed",
                        "entry point " + ep.cn() + " has malformed rule pair: " + rawPair));
                continue;
            }
            String roleName = rawPair.substring(0, sep);
            String ruleName = rawPair.substring(sep + 1);
            if (!containsIgnoreCase(owner.roleNames(), roleName)) {
                logger.trace("Rule pair {}: owner does not have role '{}', skipping", rawPair, roleName);
                continue;
            }
            hadCandidate = true;
            logger.debug("Rule pair {}: owner has role '{}', evaluating rule '{}'", rawPair, roleName, ruleName);

            Optional<Rule> ruleOpt;
            try {
                ruleOpt = ldap.findRuleByCn(ruleName);
            } catch (LdapException e) {
                warnings.add(warn("rule-not-found", "rule lookup failed for '" + ruleName + "': " + e.getMessage()));
                continue;
            }
            if (ruleOpt.isEmpty()) {
                warnings.add(warn("rule-not-found", "rule '" + ruleName + "' referenced by entry point " + ep.cn() + " not found"));
                continue;
            }

            // Role entry may be missing: don't block, but note that notification falls back to default (D8).
            Optional<Role> roleOpt;
            try {
                roleOpt = ldap.findRoleByCn(roleName);
            } catch (LdapException e) {
                warnings.add(warn("role-not-found", "role lookup failed for '" + roleName + "': " + e.getMessage()));
                roleOpt = Optional.empty();
            }
            if (roleOpt.isEmpty()) {
                warnings.add(warn("role-not-found", "role '" + roleName + "' referenced by entry point " + ep.cn() + " not found"));
            }

            RuleEvaluator.Result result = ruleEvaluator.evaluate(ruleOpt.get());
            logger.debug("Rule '{}' {} (role found={}, warnings={})",
                    ruleName, result.passed() ? "passed" : "failed", roleOpt.isPresent(), result.warnings());
            if (!result.warnings().isEmpty()) {
                for (String w : result.warnings()) {
                    warnings.add(warn("rule-warning", w));
                }
            }
            if (result.passed()) {
                boolean notify = roleOpt
                        .map(Role::sendMailNotification)
                        .map(v -> v)
                        .orElse(notificationDefault);
                logger.debug("Decision GRANTED via {}: UID={}, user_id={}, notification={}",
                        rawPair, tr.transponderId(), LogSafe.printable(card.userId()), notify);
                return new AccessDecision(
                        true,
                        ReasonCode.GRANTED,
                        notify,
                        location,
                        tr.transponderId(),
                        card.userId(),
                        owner.dn(),
                        owner.displayNameOrCn(),
                        warnings);
            }
        }
        ReasonCode code = hadCandidate ? ReasonCode.RULE_LIMITATION : ReasonCode.NO_MATCHING_ROLE;
        if (!hadCandidate) {
            logger.debug("None of the owner's roles {} appears in the entry point rule pairs {}",
                    owner.roleNames(), ep.rulePairs());
        }
        return deny(code, location, tr.transponderId(), card.userId(),
                owner.dn(), owner.displayNameOrCn(), warnings);
    }

    private AccessDecision deny(ReasonCode reason, String location, String uid, String userId,
                                String userDn, String displayName, List<StatusEvent> warnings) {
        logger.debug("Decision DENIED: reason={}, UID={}, location={}, warnings={}",
                reason, uid, location, warnings.size());
        return new AccessDecision(
                false,
                reason,
                notificationDefault,
                location,
                uid,
                userId,
                userDn,
                displayName,
                warnings);
    }

    private StatusEvent warn(String status, String description) {
        String ts = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(ZonedDateTime.now(clock));
        return new StatusEvent(ts, StatusEvent.SEVERITY_WARNING, status, description);
    }

    private static boolean containsIgnoreCase(List<String> haystack, String needle) {
        for (String s : haystack) {
            if (s.equalsIgnoreCase(needle)) return true;
        }
        return false;
    }
}
