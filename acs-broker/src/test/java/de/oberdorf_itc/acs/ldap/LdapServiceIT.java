package de.oberdorf_itc.acs.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import de.oberdorf_itc.acs.config.BrokerConfig;
import de.oberdorf_itc.acs.config.FeigSdkTrace;
import de.oberdorf_itc.acs.config.ReaderInitConfig;
import de.oberdorf_itc.acs.config.Secret;
import de.oberdorf_itc.acs.ldap.model.EntryPoint;
import de.oberdorf_itc.acs.ldap.model.Owner;
import de.oberdorf_itc.acs.ldap.model.Role;
import de.oberdorf_itc.acs.ldap.model.Rule;
import de.oberdorf_itc.acs.ldap.model.Transponder;
import de.oberdorf_itc.acs.ldap.model.ReaderEndpoint;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LdapServiceIT {

    private InMemoryDirectoryServer server;
    private LdapService service;

    @BeforeAll
    void startServer() throws Exception {
        server = InMemoryLdap.start();

        BrokerConfig cfg = new BrokerConfig(
                "0.0.0.0", 10005, true, true, 255, true, 120, 300,
                FeigSdkTrace.OFF, false, ReaderInitConfig.DISABLED,
                "mqtt.example.com", 1883, false, null, false,
                "client", null, Secret.of(null), 1, false, "oitc-acs",
                "127.0.0.1", server.getListenPort(), false, null,
                InMemoryLdap.BIND_DN, Secret.of(InMemoryLdap.BIND_PW),
                2, 5, 5,
                "ou=entrypoints,ou=acs,dc=example,dc=com",
                "ou=transponders,ou=acs,dc=example,dc=com",
                "ou=users,dc=example,dc=com",
                "ou=roles,ou=acs,dc=example,dc=com",
                "ou=rules,ou=acs,dc=example,dc=com",
                true,
                "0.0.0.0", 8080,
                "UTC", "info", "/tmp");

        LDAPConnection conn = new LDAPConnection(
                "127.0.0.1", server.getListenPort(),
                InMemoryLdap.BIND_DN, InMemoryLdap.BIND_PW);
        LDAPConnectionPool pool = new LDAPConnectionPool(conn, 2);
        service = new LdapService(pool, cfg);
    }

    @AfterAll
    void stopServer() {
        if (service != null) service.close();
        if (server != null) server.shutDown(true);
    }

    @Test
    void findReaderEndpointsForBroker_returnsOnlyAssignedEntries() {
        List<ReaderEndpoint> eps = service.findReaderEndpointsForBroker("broker-a");

        assertEquals(List.of("reader-assigned", "reader-default-port", "reader-encrypted"),
                eps.stream().map(ReaderEndpoint::cn).sorted().toList());
    }

    @Test
    void findReaderEndpointsForBroker_mapsAttributes() {
        Map<String, ReaderEndpoint> byCn = service.findReaderEndpointsForBroker("broker-a").stream()
                .collect(Collectors.toMap(ReaderEndpoint::cn, e -> e));

        ReaderEndpoint assigned = byCn.get("reader-assigned");
        assertEquals(List.of("10.1.2.10"), assigned.ipHostNumbers());
        assertEquals(10011, assigned.hostModePort());
        assertEquals(Boolean.FALSE, assigned.communicationEncrypted());

        ReaderEndpoint defaults = byCn.get("reader-default-port");
        assertNull(defaults.hostModePort());
        assertNull(defaults.communicationEncrypted());

        assertEquals(Boolean.TRUE, byCn.get("reader-encrypted").communicationEncrypted());
    }

    @Test
    void findReaderEndpointsForBroker_matchesCaseInsensitive() {
        assertEquals(3, service.findReaderEndpointsForBroker("BROKER-A").size());
    }

    @Test
    void findReaderEndpointsForBroker_unknownBrokerIsEmpty() {
        assertTrue(service.findReaderEndpointsForBroker("broker-unknown").isEmpty());
    }

    @Test
    void findEntryPointByIp_happyPath() {
        Optional<EntryPoint> ep = service.findEntryPointByIp("10.1.1.10");
        assertTrue(ep.isPresent());
        assertEquals("door-main", ep.get().cn());
        assertEquals("Front door", ep.get().location());
        assertEquals("Front door", ep.get().locationOrCn());
        assertEquals(5, ep.get().rulePairs().size());
        assertTrue(ep.get().rulePairs().contains("staff:noLimit"));
    }

    @Test
    void findEntryPointByIp_fallsBackToCnWhenLocationMissing() {
        Optional<EntryPoint> ep = service.findEntryPointByIp("10.1.1.11");
        assertTrue(ep.isPresent());
        assertNull(ep.get().location());
        assertEquals("door-back", ep.get().locationOrCn());
    }

    @Test
    void findEntryPointByIp_notFound() {
        assertTrue(service.findEntryPointByIp("192.0.2.99").isEmpty());
    }

    @Test
    void findTransponderByUid_happyPath() {
        Optional<Transponder> t = service.findTransponderByUid("AABBCCDD");
        assertTrue(t.isPresent());
        assertTrue(t.get().active());
        assertEquals("uid=jdoe,ou=users,dc=example,dc=com", t.get().ownerDn());
        assertEquals("tr-secret-xyz", t.get().randomSecret().reveal());
    }

    @Test
    void findTransponderByUid_inactive() {
        Optional<Transponder> t = service.findTransponderByUid("INACTIVE1");
        assertTrue(t.isPresent());
        assertFalse(t.get().active());
    }

    @Test
    void findTransponderByUid_noOwner() {
        Optional<Transponder> t = service.findTransponderByUid("NOOWNER1");
        assertTrue(t.isPresent());
        assertNull(t.get().ownerDn());
    }

    @Test
    void findTransponderByUid_ambiguousFailsClosed() {
        LdapException e = assertThrows(LdapException.class,
                () -> service.findTransponderByUid("DUPE0001"));
        assertTrue(e.getMessage().toLowerCase().contains("ambiguous"));
    }

    @Test
    void findTransponderByUid_notFound() {
        assertTrue(service.findTransponderByUid("NOSUCH").isEmpty());
    }

    @Test
    void findOwnerByDn_happyPath_multiValuedUid() {
        Optional<Owner> o = service.findOwnerByDn("uid=jdoe,ou=users,dc=example,dc=com");
        assertTrue(o.isPresent());
        assertEquals(2, o.get().uids().size());
        assertTrue(o.get().uids().contains("jdoe"));
        assertTrue(o.get().uids().contains("U000001"));
        assertEquals("Jane Doe", o.get().cn());
        assertEquals("Jane D.", o.get().displayName());
        assertEquals("Jane D.", o.get().displayNameOrCn());
        assertEquals("19900101", o.get().birthday());
        assertEquals(2, o.get().roleNames().size());
    }

    @Test
    void findOwnerByDn_withoutRole() {
        Optional<Owner> o = service.findOwnerByDn("uid=noroles,ou=users,dc=example,dc=com");
        assertTrue(o.isPresent());
        assertTrue(o.get().roleNames().isEmpty());
    }

    @Test
    void findOwnerByDn_fallsBackToCnWhenDisplayNameMissing() {
        Optional<Owner> o = service.findOwnerByDn("uid=noroles,ou=users,dc=example,dc=com");
        assertTrue(o.isPresent());
        assertNull(o.get().displayName());
        assertEquals("No Roles", o.get().displayNameOrCn());
    }

    @Test
    void findOwnerByDn_rejectsDnOutsideUsersBase() {
        LdapException e = assertThrows(LdapException.class, () ->
                service.findOwnerByDn("uid=outside,ou=external,dc=example,dc=com"));
        assertTrue(e.getMessage().contains("LDAP_BASEDN_USERS"));
    }

    @Test
    void findOwnerByDn_rejectsMalformedDn() {
        LdapException e = assertThrows(LdapException.class,
                () -> service.findOwnerByDn("not-a-dn"));
        assertTrue(e.getMessage().toLowerCase().contains("malformed"));
    }

    @Test
    void findOwnerByDn_notFoundReturnsEmpty() {
        Optional<Owner> o = service.findOwnerByDn("uid=ghost,ou=users,dc=example,dc=com");
        assertTrue(o.isEmpty());
    }

    @Test
    void findRoleByCn_happyPath() {
        Optional<Role> r = service.findRoleByCn("staff");
        assertTrue(r.isPresent());
        assertEquals(Boolean.TRUE, r.get().sendMailNotification());
    }

    @Test
    void findRoleByCn_sendMailNotificationAbsentReturnsNull() {
        Optional<Role> r = service.findRoleByCn("intern");
        assertTrue(r.isPresent());
        assertNull(r.get().sendMailNotification());
    }

    @Test
    void findRoleByCn_notFound() {
        // "role without role entry": the entry point references an undefined role.
        assertTrue(service.findRoleByCn("unknownRole").isEmpty());
    }

    @Test
    void findRuleByCn_allAttrsRoundTrip() {
        Optional<Rule> r = service.findRuleByCn("allRuleAttrs");
        assertTrue(r.isPresent());
        Rule rule = r.get();
        assertEquals("20260101-20261231", rule.dateFrame());
        assertEquals("0800-1800", rule.timeFrame());
        assertEquals("mo,tu,we,th,fr", rule.weekday());
        assertEquals(2, rule.weekNumberDivisor());
        assertEquals(0, rule.weekNumberOffset());
    }

    @Test
    void findRuleByCn_noLimit() {
        Optional<Rule> r = service.findRuleByCn("noLimit");
        assertTrue(r.isPresent());
        assertNull(r.get().dateFrame());
        assertNull(r.get().timeFrame());
        assertNull(r.get().weekday());
        assertNull(r.get().weekNumberDivisor());
        assertNull(r.get().weekNumberOffset());
    }

    @Test
    void findRuleByCn_notFound() {
        // "rule without rule entry": the entry point references a missing rule.
        assertTrue(service.findRuleByCn("missingRule").isEmpty());
    }

    @Test
    void filterEscapingBlocksInjection() {
        // A value with an LDAP filter metacharacter must not short-circuit the
        // search — createEqualityFilter escapes it, so the search just returns
        // "not found" instead of matching everything.
        assertNotNull(service);
        Optional<Transponder> t = service.findTransponderByUid("*)(oitcTransponderID=*");
        assertTrue(t.isEmpty());
    }
}
