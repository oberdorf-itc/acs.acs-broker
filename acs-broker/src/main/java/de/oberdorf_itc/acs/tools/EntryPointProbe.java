package de.oberdorf_itc.acs.tools;

import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.util.ssl.SSLUtil;
import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.ConfigLoader;
import de.oberdorf_itc.acs.ldap.LdapService;
import de.oberdorf_itc.acs.ldap.model.EntryPoint;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.Optional;
import javax.net.SocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Peeks at a single entry point: shows the attribute set returned by the LDAP
 * server for the first entry below {@code LDAP_BASEDN_ENTRY_POINTS}, then
 * calls {@link LdapService#findEntryPointByIp(String)} with the discovered IP
 * so the user can tell whether the broker's current attribute-name
 * expectations match what the LDAP actually serves.
 */
public final class EntryPointProbe {

    private EntryPointProbe() {}

    public static void main(String[] args) throws Exception {
        BrokerConfig cfg = ConfigLoader.fromSystemEnv();

        LDAPConnectionOptions opts = new LDAPConnectionOptions();
        opts.setConnectTimeoutMillis(cfg.ldapConnectTimeoutSeconds() * 1000);
        opts.setResponseTimeoutMillis(cfg.ldapResponseTimeoutSeconds() * 1000L);
        SocketFactory sf = cfg.ldapTls() ? tlsFactory(cfg.ldapCacertPath()) : SocketFactory.getDefault();

        try (LDAPConnection raw = new LDAPConnection(
                sf, opts,
                cfg.ldapServer(), cfg.ldapPort(),
                cfg.ldapUserDn(), cfg.ldapPassword().reveal())) {

            System.out.println("== Raw entries under " + cfg.ldapBaseDnEntryPoints() + " ==");
            SearchRequest req = new SearchRequest(
                    cfg.ldapBaseDnEntryPoints(),
                    SearchScope.ONE,
                    Filter.createPresenceFilter("objectClass"),
                    "*");
            SearchResult result;
            try {
                result = raw.search(req);
            } catch (com.unboundid.ldap.sdk.LDAPSearchException sizeHit) {
                // SizeLimitExceeded still carries the entries that made it back.
                result = sizeHit.getSearchResult();
            }
            if (result.getEntryCount() == 0) {
                System.out.println("(no entries)");
                System.exit(2);
            }
            for (SearchResultEntry e : result.getSearchEntries()) {
                System.out.println("DN: " + e.getDN());
                e.getAttributes().forEach(a -> {
                    for (String v : a.getValues()) {
                        System.out.println("  " + a.getName() + ": " + v);
                    }
                });
                System.out.println();
            }
            SearchResultEntry e = result.getSearchEntries().get(0);

            String ip = e.getAttributeValue("ipHostNumber");
            if (ip == null) {
                System.out.println("\nNo ipHostNumber on that entry; skipping LdapService lookup.");
                return;
            }

            System.out.println();
            System.out.println("== Broker LdapService.findEntryPointByIp(\"" + ip + "\") ==");
            try (LdapService ldap = LdapService.connect(cfg)) {
                Optional<EntryPoint> ep = ldap.findEntryPointByIp(ip);
                if (ep.isEmpty()) {
                    System.out.println("Result: EMPTY — broker's filter did not match the entry.");
                    System.out.println("This is the expected outcome while the LDAP still carries the"
                            + " old objectClass oitcACSAccessPointExtension / attribute oitcACSAccesPointRules.");
                    System.exit(3);
                }
                System.out.println("Result: FOUND");
                System.out.println("  cn:         " + ep.get().cn());
                System.out.println("  location:   " + ep.get().location());
                System.out.println("  rulePairs:  " + ep.get().rulePairs());
            }
        }
    }

    private static SocketFactory tlsFactory(String cacertPath) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        if (cacertPath == null) {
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
