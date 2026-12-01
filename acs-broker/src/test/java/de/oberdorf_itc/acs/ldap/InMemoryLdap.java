package de.oberdorf_itc.acs.ldap;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.schema.Schema;
import com.unboundid.ldif.LDIFException;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Helper that spins up an {@link InMemoryDirectoryServer} pre-loaded with the
 * OITC schemas and the synthetic fixture LDIF under {@code src/test/resources/ldap}.
 */
final class InMemoryLdap {

    static final String BASE_DN = "dc=example,dc=com";
    static final String BIND_DN = "cn=Directory Manager";
    static final String BIND_PW = "test-password";

    private InMemoryLdap() {}

    static InMemoryDirectoryServer start() throws LDAPException, IOException, LDIFException {
        InMemoryDirectoryServerConfig cfg = new InMemoryDirectoryServerConfig(BASE_DN);
        cfg.addAdditionalBindCredentials(BIND_DN, BIND_PW);
        cfg.setSchema(loadSchema());
        // Our LDIF includes auxiliary classes without a formal structural pair in
        // some cases; disable strict enforcement so loading always succeeds.
        cfg.setEnforceAttributeSyntaxCompliance(false);
        cfg.setEnforceSingleStructuralObjectClass(false);
        cfg.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("default", 0));

        InMemoryDirectoryServer ds = new InMemoryDirectoryServer(cfg);
        ds.importFromLDIF(true, copyResourceToTemp("/ldap/fixtures.ldif").toString());
        ds.startListening();
        return ds;
    }

    private static Schema loadSchema() throws IOException, LDAPException, LDIFException {
        StringBuilder ldif = new StringBuilder();
        ldif.append("dn: cn=schema\n");
        ldif.append("objectClass: top\n");
        ldif.append("objectClass: ldapSubentry\n");
        ldif.append("objectClass: subschema\n");
        ldif.append("cn: schema\n");
        appendOpenLdapSchema(ldif, "/ldap/oitc-desfire.schema");
        appendOpenLdapSchema(ldif, "/ldap/oitc-acs.schema");
        // ipHost / device live in nis/cosine schemas; add minimal definitions so
        // the entry-point entries pass schema parsing even if those are absent
        // from the default standard schema.
        ldif.append("attributeTypes: ( 1.3.6.1.1.1.1.19 NAME 'ipHostNumber' "
                + "DESC 'IPv4 address' EQUALITY caseIgnoreIA5Match SYNTAX 1.3.6.1.4.1.1466.115.121.1.26 )\n");
        ldif.append("objectClasses: ( 1.3.6.1.1.1.2.6 NAME 'ipHost' SUP top AUXILIARY "
                + "MUST ( cn $ ipHostNumber ) MAY ( l $ description $ manager ) )\n");

        Path tmp = Files.createTempFile("oitc-schema-", ".ldif");
        Files.writeString(tmp, ldif.toString());
        tmp.toFile().deleteOnExit();
        return Schema.mergeSchemas(
                Schema.getDefaultStandardSchema(),
                Schema.getSchema(tmp.toFile()));
    }

    private static void appendOpenLdapSchema(StringBuilder ldif, String resource) throws IOException {
        try (InputStream in = Objects.requireNonNull(
                InMemoryLdap.class.getResourceAsStream(resource), "missing resource " + resource)) {
            String content = new String(in.readAllBytes());

            StringBuilder def = new StringBuilder();
            String activeKind = null;
            for (String rawLine : content.split("\n")) {
                String line = rawLine.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;

                if (line.regionMatches(true, 0, "attributetype ", 0, "attributetype ".length())) {
                    flush(ldif, def, activeKind);
                    activeKind = "attributeTypes";
                    def.setLength(0);
                    def.append(line.substring("attributetype ".length()));
                } else if (line.regionMatches(true, 0, "objectclass ", 0, "objectclass ".length())) {
                    flush(ldif, def, activeKind);
                    activeKind = "objectClasses";
                    def.setLength(0);
                    def.append(line.substring("objectclass ".length()));
                } else {
                    if (def.length() > 0) {
                        def.append(' ').append(line);
                    }
                }
            }
            flush(ldif, def, activeKind);
        }
    }

    private static void flush(StringBuilder ldif, StringBuilder def, String kind) {
        if (kind == null || def.length() == 0) return;
        ldif.append(kind).append(": ").append(def.toString().trim()).append('\n');
    }

    private static Path copyResourceToTemp(String resource) throws IOException {
        try (InputStream in = Objects.requireNonNull(
                InMemoryLdap.class.getResourceAsStream(resource), "missing resource " + resource)) {
            File f = File.createTempFile("oitc-fixture-", ".ldif");
            f.deleteOnExit();
            Files.copy(new ByteArrayInputStream(in.readAllBytes()), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return f.toPath();
        }
    }
}
