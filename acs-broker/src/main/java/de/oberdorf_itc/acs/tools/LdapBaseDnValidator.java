package de.oberdorf_itc.acs.tools;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPSearchException;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.util.ssl.SSLUtil;
import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.ConfigLoader;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.List;
import javax.net.SocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Operational helper: connects to the LDAP server defined in the environment,
 * then verifies that every base DN referenced by the broker exists.
 *
 * <p>Usage: load the normal {@code .envrc} (so {@code LDAP_SERVER},
 * {@code LDAP_USERDN}, {@code LDAP_PASSWORD_FILE}, {@code LDAP_BASEDN_*} are
 * set) and run
 * {@code java -cp 'target/acs-broker-*.jar:target/dependency/*'
 *   de.oberdorf_itc.acs.tools.LdapBaseDnValidator}.
 * Exit code 0 iff all base DNs resolve.</p>
 */
public final class LdapBaseDnValidator {

    private LdapBaseDnValidator() {}

    public static void main(String[] args) throws Exception {
        BrokerConfig cfg = ConfigLoader.fromSystemEnv();
        System.out.printf("LDAP server: %s:%d  TLS=%s  bindDn=%s%n",
                cfg.ldapServer(), cfg.ldapPort(), cfg.ldapTls(), cfg.ldapUserDn());

        LDAPConnectionOptions opts = new LDAPConnectionOptions();
        opts.setConnectTimeoutMillis(cfg.ldapConnectTimeoutSeconds() * 1000);
        opts.setResponseTimeoutMillis(cfg.ldapResponseTimeoutSeconds() * 1000L);

        SocketFactory sf = cfg.ldapTls() ? tlsFactory(cfg.ldapCacertPath()) : SocketFactory.getDefault();
        try (LDAPConnection conn = new LDAPConnection(
                sf, opts,
                cfg.ldapServer(), cfg.ldapPort(),
                cfg.ldapUserDn(), cfg.ldapPassword().reveal())) {
            System.out.println("Bind OK\n");

            record Entry(String label, String dn) {}
            List<Entry> baseDns = List.of(
                    new Entry("LDAP_BASEDN_ENTRY_POINTS", cfg.ldapBaseDnEntryPoints()),
                    new Entry("LDAP_BASEDN_TRANSPONDERS", cfg.ldapBaseDnTransponders()),
                    new Entry("LDAP_BASEDN_USERS",        cfg.ldapBaseDnUsers()),
                    new Entry("LDAP_BASEDN_ACCESS_ROLES", cfg.ldapBaseDnAccessRoles()),
                    new Entry("LDAP_BASEDN_ACCESS_RULES", cfg.ldapBaseDnAccessRules()));

            boolean allOk = true;
            for (Entry e : baseDns) {
                System.out.printf("%-28s %s%n", e.label(), e.dn());
                if (!checkDn(conn, e.dn())) {
                    allOk = false;
                }
                System.out.println();
            }
            System.exit(allOk ? 0 : 2);
        }
    }

    private static boolean checkDn(LDAPConnection conn, String dn) {
        try {
            DN parsed = new DN(dn);
            SearchRequest base = new SearchRequest(
                    parsed.toNormalizedString(),
                    SearchScope.BASE,
                    Filter.createPresenceFilter("objectClass"),
                    "objectClass", "ou", "cn");
            SearchResult r = conn.search(base);
            if (r.getEntryCount() == 0) {
                System.out.println("  [MISSING] base DN exists but returned no entry");
                return false;
            }
            System.out.println("  [OK]      objectClass = " + String.join(", ",
                    r.getSearchEntries().get(0).getAttributeValues("objectClass")));

            SearchRequest children = new SearchRequest(
                    parsed.toNormalizedString(),
                    SearchScope.ONE,
                    Filter.createPresenceFilter("objectClass"));
            children.setSizeLimit(1);
            try {
                SearchResult childResult = conn.search(children);
                System.out.println("  children: "
                        + (childResult.getEntryCount() > 0 ? "present (≥1)" : "none directly below"));
            } catch (LDAPSearchException ignored) {
                System.out.println("  children: not readable or empty");
            }
            return true;
        } catch (LDAPSearchException e) {
            if (e.getResultCode().intValue() == 32) {
                System.out.println("  [MISSING] no such object");
            } else {
                System.out.println("  [ERROR]   " + e.getResultCode() + " — " + e.getDiagnosticMessage());
            }
            return false;
        } catch (LDAPException e) {
            System.out.println("  [ERROR]   " + e.getMessage());
            return false;
        }
    }

    private static SocketFactory tlsFactory(String cacertPath) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        if (cacertPath == null) {
            // Fall back to the JVM default trust store (used as a self-service
            // convenience when LDAP_CACERT_FILE is not configured).
            tmf.init((KeyStore) null);
        } else {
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
            tmf.init(trustStore);
        }
        return new SSLUtil(tmf.getTrustManagers()).createSSLSocketFactory();
    }
}
