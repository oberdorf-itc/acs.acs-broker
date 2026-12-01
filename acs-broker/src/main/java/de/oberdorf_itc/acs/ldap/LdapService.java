package de.oberdorf_itc.acs.ldap;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPSearchException;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.util.ssl.SSLUtil;
import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.Secret;
import de.oberdorf_itc.acs.ldap.model.EntryPoint;
import de.oberdorf_itc.acs.ldap.model.Owner;
import de.oberdorf_itc.acs.ldap.model.Role;
import de.oberdorf_itc.acs.ldap.model.Rule;
import de.oberdorf_itc.acs.ldap.model.Transponder;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin, read-only repository on top of an UnboundID {@link LDAPConnectionPool}.
 *
 * <p>All lookups:</p>
 * <ul>
 *   <li>build filters with {@link Filter#createEqualityFilter(String, String)}
 *       so attribute values are escaped at source (D10, no injection);</li>
 *   <li>return {@link Optional#empty()} when the entry is absent;</li>
 *   <li>throw {@link LdapException} if more than one entry matches, if the
 *       input DN is malformed, or if the transport itself fails (D9).</li>
 * </ul>
 */
public final class LdapService implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(LdapService.class);

    private static final String[] ENTRY_POINT_ATTRS = {"cn", "l", "oitcACSAccesPointRules"};
    private static final String[] TRANSPONDER_ATTRS = {
            "oitcTransponderID",
            "oitcACSTransponderIsActive",
            "oitcACSTransponderOwnerDN",
            "oitcACSTransponderRandomSecret"
    };
    private static final String[] OWNER_ATTRS = {"uid", "cn", "displayName", "oitcBirthday", "oitcACSRoleName"};
    private static final String[] ROLE_ATTRS = {"cn", "oitcACSSendMailNotification"};
    private static final String[] RULE_ATTRS = {
            "cn",
            "oitcACSLimitationDateFrame",
            "oitcACSLimitationTimeFrame",
            "oitcACSLimitationWeekday",
            "oitcACSLimitationWeekNumberDivisor",
            "oitcACSLimitationWeekNumberOffset"
    };

    private final LDAPConnectionPool pool;
    private final BrokerConfig config;
    private final DN usersBaseDn;

    LdapService(LDAPConnectionPool pool, BrokerConfig config) {
        this.pool = pool;
        this.config = config;
        try {
            this.usersBaseDn = new DN(config.ldapBaseDnUsers());
        } catch (LDAPException e) {
            throw new LdapException("Invalid LDAP_BASEDN_USERS: " + config.ldapBaseDnUsers(), e);
        }
    }

    public static LdapService connect(BrokerConfig config) {
        try {
            LDAPConnectionOptions opts = new LDAPConnectionOptions();
            opts.setConnectTimeoutMillis(config.ldapConnectTimeoutSeconds() * 1000);
            opts.setResponseTimeoutMillis(config.ldapResponseTimeoutSeconds() * 1000L);

            SocketFactory socketFactory = config.ldapTls()
                    ? buildSslSocketFactory(config.ldapCacertPath())
                    : SocketFactory.getDefault();
            LDAPConnection conn = new LDAPConnection(
                    socketFactory,
                    opts,
                    config.ldapServer(),
                    config.ldapPort(),
                    config.ldapUserDn(),
                    config.ldapPassword().reveal());

            LDAPConnectionPool pool = new LDAPConnectionPool(conn, config.ldapConnectionPoolSize());
            logger.info("Connected to LDAP at {}:{} (TLS={}, pool={})",
                    config.ldapServer(), config.ldapPort(), config.ldapTls(),
                    config.ldapConnectionPoolSize());
            return new LdapService(pool, config);
        } catch (LDAPException | GeneralSecurityException | IOException e) {
            throw new LdapException("Failed to connect to LDAP", e);
        }
    }

    public Optional<EntryPoint> findEntryPointByIp(String ipHostNumber) {
        Filter f = Filter.createANDFilter(
                Filter.createEqualityFilter("objectClass", "ipHost"),
                Filter.createEqualityFilter("objectClass", "oitcACSAccessPointExtension"),
                Filter.createEqualityFilter("ipHostNumber", ipHostNumber));
        return exactlyOne(config.ldapBaseDnEntryPoints(), SearchScope.SUB, f, ENTRY_POINT_ATTRS)
                .map(e -> new EntryPoint(
                        e.getDN(),
                        e.getAttributeValue("cn"),
                        e.getAttributeValue("l"),
                        asList(e.getAttributeValues("oitcACSAccesPointRules"))));
    }

    public Optional<Transponder> findTransponderByUid(String transponderId) {
        Filter f = Filter.createANDFilter(
                Filter.createEqualityFilter("objectClass", "oitcTransponder"),
                Filter.createEqualityFilter("objectClass", "oitcACSTransponderExtension"),
                Filter.createEqualityFilter("oitcTransponderID", transponderId));
        return exactlyOne(config.ldapBaseDnTransponders(), SearchScope.SUB, f, TRANSPONDER_ATTRS)
                .map(e -> new Transponder(
                        e.getDN(),
                        e.getAttributeValue("oitcTransponderID"),
                        parseBool(e.getAttributeValue("oitcACSTransponderIsActive"), false),
                        e.getAttributeValue("oitcACSTransponderOwnerDN"),
                        Secret.of(e.getAttributeValue("oitcACSTransponderRandomSecret"))));
    }

    public Optional<Owner> findOwnerByDn(String ownerDn) {
        DN parsed;
        try {
            parsed = new DN(ownerDn);
        } catch (LDAPException e) {
            throw new LdapException("Malformed owner DN: " + ownerDn, e);
        }
        if (!usersBaseDn.isAncestorOf(parsed, false)) {
            throw new LdapException("Owner DN is not below LDAP_BASEDN_USERS: " + ownerDn);
        }

        Filter f = Filter.createEqualityFilter("objectClass", "inetOrgPerson");
        return exactlyOne(parsed.toNormalizedString(), SearchScope.BASE, f, OWNER_ATTRS)
                .map(e -> new Owner(
                        e.getDN(),
                        asList(e.getAttributeValues("uid")),
                        e.getAttributeValue("cn"),
                        e.getAttributeValue("displayName"),
                        e.getAttributeValue("oitcBirthday"),
                        asList(e.getAttributeValues("oitcACSRoleName"))));
    }

    public Optional<Role> findRoleByCn(String roleCn) {
        Filter f = Filter.createANDFilter(
                Filter.createEqualityFilter("objectClass", "oitcACSRoleExtension"),
                Filter.createEqualityFilter("cn", roleCn));
        return exactlyOne(config.ldapBaseDnAccessRoles(), SearchScope.SUB, f, ROLE_ATTRS)
                .map(e -> new Role(
                        e.getDN(),
                        e.getAttributeValue("cn"),
                        parseNullableBool(e.getAttributeValue("oitcACSSendMailNotification"))));
    }

    public Optional<Rule> findRuleByCn(String ruleCn) {
        Filter f = Filter.createANDFilter(
                Filter.createEqualityFilter("objectClass", "oitcACSAccessLimitation"),
                Filter.createEqualityFilter("cn", ruleCn));
        return exactlyOne(config.ldapBaseDnAccessRules(), SearchScope.SUB, f, RULE_ATTRS)
                .map(e -> new Rule(
                        e.getDN(),
                        e.getAttributeValue("cn"),
                        e.getAttributeValue("oitcACSLimitationDateFrame"),
                        e.getAttributeValue("oitcACSLimitationTimeFrame"),
                        e.getAttributeValue("oitcACSLimitationWeekday"),
                        e.getAttributeValueAsInteger("oitcACSLimitationWeekNumberDivisor"),
                        e.getAttributeValueAsInteger("oitcACSLimitationWeekNumberOffset")));
    }

    @Override
    public void close() {
        pool.close();
    }

    private Optional<SearchResultEntry> exactlyOne(String baseDn, SearchScope scope, Filter f, String[] attrs) {
        try {
            SearchRequest req = new SearchRequest(baseDn, scope, f, attrs);
            req.setSizeLimit(2);
            req.setTimeLimitSeconds(config.ldapResponseTimeoutSeconds());
            SearchResult result = pool.search(req);
            int count = result.getEntryCount();
            if (count == 0) {
                return Optional.empty();
            }
            if (count > 1) {
                throw new LdapException(
                        "Ambiguous LDAP result for filter " + f.toNormalizedString()
                                + " under " + baseDn + ": got " + count + " entries");
            }
            return Optional.of(result.getSearchEntries().get(0));
        } catch (LDAPSearchException e) {
            // "no such object" (32) means the base DN is empty — treat as not found.
            if (e.getResultCode().intValue() == 32) {
                return Optional.empty();
            }
            throw new LdapException("LDAP search failed: " + e.getDiagnosticMessage(), e);
        }
    }

    private static List<String> asList(String[] values) {
        return values == null ? List.of() : List.of(values);
    }

    private static boolean parseBool(String value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        return value.equalsIgnoreCase("TRUE");
    }

    private static Boolean parseNullableBool(String value) {
        if (value == null) {
            return null;
        }
        return value.equalsIgnoreCase("TRUE");
    }

    private static SSLSocketFactory buildSslSocketFactory(String cacertPath)
            throws GeneralSecurityException, IOException {
        if (cacertPath == null) {
            throw new GeneralSecurityException(
                    "LDAP_TLS=true requires LDAP_CACERT_FILE (no trust-all allowed)");
        }
        CertificateFactory certFactory = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs;
        try (InputStream in = new FileInputStream(cacertPath)) {
            certs = certFactory.generateCertificates(in);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        int idx = 0;
        for (Certificate cert : certs) {
            trustStore.setCertificateEntry("ldap_ca_" + idx++, cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLUtil sslUtil = new SSLUtil(tmf.getTrustManagers());
        return sslUtil.createSSLSocketFactory();
    }
}
