# ACS Broker v3 – Design & Handover

Status: design agreed, implementation not started (as of 2026-12-01).
Target branch: `development` of `oberdorf-itc/acs.acs-broker`.
Audience: developers and Claude Code sessions working in this repository. Link this file from `CLAUDE.md`.

---

## 1. Scope

The ACS Broker receives FEIG reader notifications (Notification Mode, TCP port `10005`), validates the transponder against LDAP and publishes the decision via MQTT.

In scope:

- Notification listener for FEIG ID CPR50.10-E (FEIG SDK 7.3.0, Java).
- Access decision (transponder, owner, card hash, roles, rules).
- MQTT publishing of access and status events.
- Prometheus metrics.

Out of scope (handled by other v3 services, consuming the broker's MQTT events):

| Legacy function (v2) | v3 owner |
|---|---|
| Reader LED/buzzer (`SetOutput`) | FEIG Reader Notify Service |
| Door relay (`OpenDoor`) | Relay Control Service |
| Mail notification (`Sendmail`) | SMTP Bridge Service |
| Host-mode commands, CPU/system reset (port 10001) | FEIG Reader Communication API — except the startup initialization of D13 |

---

## 2. Decisions

| ID | Decision |
|---|---|
| D1 | Language Java 25, Maven. FEIG SDK 7.3.0 (`de.feig.fedm.*`). The legacy FEDM 4.x API (`FedmIscReader`, `FedmTaskListener`, `startAsyncTask`) is not used anymore. |
| D2 | **Reader crypto mode (CFG0) on the notification channel is no longer supported.** SDK 7.3.0 has no equivalent of the legacy `FedmTaskOption.setCryptoMode/setAuthentKey`. The reader must send plain notifications; run the channel in an isolated VLAN. |
| D3 | Card data format stays unchanged (compatibility with issued cards), see §4. |
| D4 | The card `user_id` must equal **any** of the owner's `uid` values. This value is used for the hash and for the MQTT field `user_id`. |
| D5 | Rule semantics are taken over from the legacy `LDAPHandler.checkRuleSetForAccess`, plus week-number evaluation (was commented out), see §6. |
| D6 | User without any `oitcACSRoleName` → denied. A role only counts if the entry point has a `<role>:<rule>` pair for it. |
| D7 | Missing LDAP entries (rule, role, malformed pair) → MQTT status `warning` + log entry. Missing role entry does not block access (rule decides); missing rule entry skips the pair. |
| D8 | `notification` flag: on grant from `oitcACSSendMailNotification` of the granting role; otherwise (role entry/attribute missing, or denied) `ACS_NOTIFICATION_DEFAULT`. |
| D9 | Fail closed: any LDAP error, parse error or ambiguity → denied. |
| D10 | LDAP filter templates from env (`LDAP_FILTER_*`) are removed. Filters are built in code with escaping (no injection). |
| D11 | Keep-alive watchdog only reports (MQTT status `error`); the broker does not reset readers at runtime. The startup initialization (D13) is the only exception. |
| D12 | Production LDIF/backup data must never be committed. Tests use synthetic fixtures only. |
| D13 | **Provisional, pending hardware test (O10).** At startup, before the notification listener, the broker initializes the readers assigned to it like the legacy server: host-mode connect, [0x66] read reader info, [0x63] CPU reset, disconnect. Assignment via the entry point attribute `oitcACSBrokerID` = `ACS_BROKER_ID`. Only readers with `oitcACSReaderCommunicationEncrypted: FALSE` are contacted (SDK 7.3.0 cannot do the reader encryption). All other host-mode communication stays with the FEIG Reader Communication API. Failures never stop the broker. |

---

## 3. FEIG SDK 7.3.0 integration

Verified against the SDK sources (`fedm-java-api-7.3.0-sources.jar`) and the samples in the SDK manual ("Notification Mode Sample Old Reader").

The CPR50.10 uses the "old reader" protocol: transponder data as `[0x22]` Read Buffer response, acknowledged with `[0x32]`; keep-alive as `[0x6E]` Reader Diagnostic Mode 1 (System Manual H90201-10e, ch. 7.1).

Start sequence:

```java
ReaderModule reader = new ReaderModule(RequestMode.UniDirectional);
reader.setReaderType(ReaderType.CPR50_XX);             // = 84, needed to interpret diagnostic data
reader.brm().setSendAcknowlegdeToBrmEvent_0x22(true);  // SDK default is FALSE
reader.brm().setQueueMaxItemCount(n);
reader.async().startNotification(readerListener);       // IReaderListener
ListenerParam p = ListenerParam.createTcpListenerParam(port, listenAddr, tcpKeepAlive);
reader.startListenerThread(p, connectListener);         // IConnectListener
```

Event handling in `IReaderListener.onNewRequest()`:

- Loop `async().popEvent(IntRef state)` until `EventType.Invalid`; log non-zero `state`.
- `BrmEvent` → loop `brm().popItem()`; per item: `tag().iddToHexString()` (UID), `dataBlocks().blocks()` (card data, check `dataBlocks().isValid()`).
- `DiagEvent` → loop `diagnostic().popItem()` → keep-alive.
- All other event types: log at DEBUG and ignore.

Rules:

- `onNewRequest()` runs in an SDK thread and must be reentrant and short. Copy the data and hand it off to an `ExecutorService`; never do LDAP/MQTT in the callback.
- Queue access (`popItem`, `popEvent`) is thread-safe; all other `ReaderModule` functions must be called from the same thread.
- **The callback carries no reader IP.** Source IP via `IConnectListener.onConnect(PeerInfo).ipAddress()` and/or `reader.currentConnector().tcpIpAddress()` → see open item O2.
- Process every `BrmItem` (legacy processed only the last table row).
- Shutdown: `stopListenerThread()` → `async().stopNotification()` → `close()`.

Native libraries: `ReaderModule` loads `libfedm4j.so` via `System.loadLibrary` → `-Djava.library.path=...` and `--enable-native-access=ALL-UNNAMED`.

- `fedm-service-java-api` only contains firmware-update classes (`FwUpdateModule`).
- `fedm-funit-java-api` only contains function units (e.g. people counter).
- Neither is needed for the broker; remove both dependencies unless a concrete use appears.
- Unit tests must never instantiate `ReaderModule` (it needs native code). Keep the SDK behind an adapter interface.

---

## 4. Card data and hash

Written by the card management system (DESFire standard data file, offset 0):

```java
String hashsumInput = userID + "/" + userName + "/" + birthday + "/" + TID + "/" + transponderSecret;
String hashsum = MD5(hashsumInput);                 // hex
String dataToFile = userID + "," + hashsum;
byte[] fileData = dataToFile.getBytes("UTF-8");     // written at offset 0, length = fileData.length
```

Mapping to LDAP:

- `userName` = owner `cn`.
- `birthday` = owner `oitcBirthday` (`yyyyMMdd`).
- `TID` = `oitcTransponderID`.
- `transponderSecret` = `oitcACSTransponderRandomSecret`.

The legacy writer selects the uid matching `^U[0-9]{6}$`. This is compatible with D4.

Parser (`CardData`):

1. Decode `dataBlocks().blocks()` as UTF-8; strip trailing `0x00` and whitespace (the reader may deliver padded blocks).
2. Split at the first `,` → exactly two non-empty parts; part 2 must match `^[0-9a-fA-F]{32}$`.
3. Otherwise → denied, reason `INVALID_CARD_DATA`.

Verification:

- Recompute MD5 over UTF-8 input using the **LDAP** values and the card `user_id`.
- Compare lowercase hex with `MessageDigest.isEqual` (constant time).
- Never log hash, hash input or secret at any level.

UID normalisation:

- Uppercase hex, validate `^[0-9A-F]{8,20}$`.
- The legacy code reversed the byte order of the serial number (`FormatConversionTools.reverseHEXString`). Make it configurable via `FEIG_UID_REVERSE_BYTES`, see O1.

---

## 5. LDAP data model (production)

All base DNs come from configuration.

Production DIT notes:

- Entry points currently live under `ou=Access Points,ou=OITC Access Control System,…` in the production LDAP. This is the value `LDAP_BASEDN_ENTRY_POINTS` ships with in `.envrc`.
- The target OU is `ou=Entry Points` (as used in the sample `dit.ldif` and documented in `acs.documentation/resources/openldap/dit.ldif`). A future migration will rename the production OU; until then the broker reads whatever `LDAP_BASEDN_ENTRY_POINTS` points at.
- **Schema rename** (broker‑side done, production LDAP pending): the "AccessPoint"/"AccesPoint" naming in `oitc-acs.schema` has been retired in favour of "EntryPoint":

  | Old name (still in production LDAP) | New name (broker + schemas + docs) |
  | --- | --- |
  | attribute `oitcACSAccesPointRules` (with the "Acces" typo) | attribute `oitcACSEntryPointRules` |
  | objectClass `oitcACSAccessPointExtension` | objectClass `oitcACSEntryPointExtension` |

  The broker code (`LdapService`), the authoritative schema (`doc/oitc-acs.schema` + `acs.documentation/resources/openldap/oitc-acs.schema`), the test schema copy, the test LDIF fixtures, and the EntryPoint record javadoc have all been flipped to the new names. The production LDAP migration (push updated schema, rename `objectClass` + attribute on every entry point entry, move the OU) is enumerated in §11 Step 6 and must happen before the broker can be deployed against production.

| Object | Object classes | Lookup | Attributes used |
|---|---|---|---|
| Entry point | `ipHost`, `oitcACSEntryPointExtension` (+ `device`) | `ipHostNumber = <reader IP>` | `cn`, `l` (location), `oitcACSEntryPointRules` (multi, format `<role>:<rule>`) |
| Entry point (D13 startup init) | as above | `ipHostNumber=*` and `oitcACSBrokerID = <ACS_BROKER_ID>` (index `pres,eq`) | `cn`, `ipHostNumber` (exactly one IPv4), `oitcACSReaderHostModeTCPPort` (default `10001`), `oitcACSReaderCommunicationEncrypted` (must be `FALSE`) |
| Transponder | `oitcTransponder`, `oitcACSTransponderExtension` | `oitcTransponderID = <UID>` | `oitcACSTransponderIsActive`, `oitcACSTransponderOwnerDN`, `oitcACSTransponderRandomSecret` |
| User | `inetOrgPerson`, `oitcACSUserExtension` | base search on owner DN | `uid` (multi!), `cn`, `displayName` (optional, unused in production), `oitcBirthday`, `oitcACSRoleName` (multi) |
| Role | `organizationalRole`, `oitcACSRoleExtension` | `cn = <role>` | `oitcACSSendMailNotification` |
| Rule | `oitcACSAccessLimitation` | `cn = <rule>` | `oitcACSLimitationDateFrame`, `…TimeFrame`, `…Weekday`, `…WeekNumberDivisor`, `…WeekNumberOffset` |

Rules for LDAP access:

- Bind as `uid=Access Control Server,ou=Technical Accounts,…`. The `slapd.conf` ACLs grant read on the ACS subtree including `oitcACSTransponderRandomSecret`; users are readable by authenticated users. The account exists in production but is missing in the sample `dit.ldif`.
- Every lookup must return exactly one entry. 0 → "not found"; more than 1 → error, denied.
- The owner DN must be located below `LDAP_BASEDN_USERS` (defence against manipulated owner references).
- Role and rule names are compared case-insensitively (legacy behaviour).

---

## 6. Access decision

Ordered steps. Each failure stops processing → `denied` with an internal reason code. Reason codes go to logs and metrics, not into the AccessEvent: the schema has `additionalProperties: false`.

| # | Check | Reason on failure | Extra status |
|---|---|---|---|
| 1 | Reader IP valid IPv4, UID valid, card data parsable | `INVALID_CARD_DATA` / `INVALID_INPUT` | warning |
| 2 | Entry point found by IP | `UNKNOWN_ENTRY_POINT` | warning |
| 3 | Transponder found | `UNKNOWN_TRANSPONDER` | – |
| 4 | Transponder active | `TRANSPONDER_INACTIVE` | – |
| 5 | Owner DN set and below users base | `NO_OWNER` | warning |
| 6 | Owner entry readable | `OWNER_NOT_FOUND` | warning |
| 7 | Card `user_id` ∈ owner `uid` values | `USER_ID_MISMATCH` | – |
| 8 | `cn`, `oitcBirthday`, secret present; hash matches | `DATA_INCOMPLETE` / `HASH_MISMATCH` | warning / – |
| 9 | Owner has ≥ 1 role | `NO_ROLE` | – |
| 10 | Candidate pairs = entry-point pairs whose role ∈ user roles | `NO_MATCHING_ROLE` | – |
| 11 | Evaluate candidates in attribute order; first passing rule grants | `RULE_LIMITATION` | see below |
| – | Any LDAP/technical error | `INTERNAL_ERROR` | error |

Step 11 details:

- Malformed pair (no `:`) → warning, skip.
- Rule entry missing → warning, skip pair.
- Role entry missing → warning, evaluate the rule anyway; the notification default applies.

### Rule evaluation

`now = ZonedDateTime.now(clock)` with `ZoneId.of(TZ)`; inject `Clock` for tests.

- An unset attribute means no limitation. All set attributes must pass (AND).
- Unparsable value → rule fails + warning (fail closed).

| Attribute | Format | Semantics |
|---|---|---|
| `oitcACSLimitationDateFrame` | `yyyyMMdd-yyyyMMdd` | start ≤ today ≤ end (inclusive) |
| `oitcACSLimitationTimeFrame` | `HHmm-HHmm` | start ≤ now(HHmm) ≤ end, inclusive. **No wrap over midnight** (start > end never matches; log a warning). Legacy behaviour. |
| `oitcACSLimitationWeekday` | `mo,tu,we,th,fr,sa,su` (comma list) | today's weekday in list (trimmed, case-insensitive) |
| `oitcACSLimitationWeekNumberDivisor` | integer > 0 | `(isoWeek + offset) % divisor == 0`, `isoWeek = now.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)` in TZ. Divisor ≤ 0 → invalid → rule fails. |
| `oitcACSLimitationWeekNumberOffset` | integer, default 0 | only used together with divisor; alone no effect |

Example: divisor 2, offset 0 → even ISO weeks; divisor 2, offset 1 → odd ISO weeks.

---

## 7. MQTT output

Topics (`MQTT_TOPIC_PREFIX` is required):

- `{prefix}/entrypoints/{readerIp}/access` → AccessEvent.
- `{prefix}/entrypoints/{readerIp}/status` → StatusEvent.

`readerIp` must be validated as IPv4 before it is used in a topic (no `+`, `#`, `/`).

AccessEvent (schema: `mqtt-message-reference.md`):

| Field | Source |
|---|---|
| `timestamp` | ISO 8601 with offset, zone `TZ` |
| `entrypoint_ip` | reader IP |
| `entrypoint_location` | entry point `l`, fallback `cn` |
| `transponder_uid` | normalised UID |
| `user_id` | card `user_id` |
| `user_dn` | owner DN |
| `user_display_name` | `displayName`, fallback `cn` |
| `status` | `granted` / `denied` |
| `notification` | D8 |

A denied event must always be published, because the Notify Service needs it for the red LED. Problem: unknown owner vs. required schema fields, see O4.

StatusEvent cases:

| Case | Severity |
|---|---|
| Keep-alive received | info |
| Keep-alive missing longer than `FEIG_KEEPALIVE_TIMEOUT_SECONDS` | error |
| Reader connect / disconnect | info |
| Missing role/rule entry, malformed rule pair or value | warning |
| Invalid card data | warning |
| LDAP unavailable | error |

JSON:

- Hand-written serialiser is fine.
- Escaping must cover `"`, `\` and all control characters `< 0x20` (`\u00XX`).
- Field order as in the schema.

---

## 8. Configuration (environment variables)

`*_FILE` variants read the value from a file (Docker secrets). Values are never logged; log only "set/not set".

| Variable | Default | Notes |
|---|---|---|
| `FEIG_LISTENER_ADDR` / `FEIG_LISTENER_PORT` | `0.0.0.0` / `10005` | |
| `FEIG_TCP_KEEPALIVE` | `true` | `ListenerParam` TCP keep-alive |
| `FEIG_NOTIFY_ACK` | `true` | `setSendAcknowlegdeToBrmEvent_0x22` |
| `FEIG_BRM_QUEUE_MAX` | `255` | `brm().setQueueMaxItemCount` |
| `FEIG_UID_REVERSE_BYTES` | `true` (provisional, legacy) | verify on hardware (O1) |
| `FEIG_KEEPALIVE_TIMEOUT_SECONDS` | `120` | must exceed the reader keep-alive interval (CFG41) |
| `FEIG_SDK_TRACE` / `FEIG_SDK_TRACE_PATH` | off / stdout | `TraceLogManager.setParameter` before the first `ReaderModule`; tokens `feisp-communication`, `feisp-manager`, `feisp-error`, `fedm-trace`, `fedm-error`, `all`. Debug only. |
| `FEIG_PROTOCOL_LOG` | `false` | `ReaderModule.log()` queue logger, drained to SLF4J logger `de.oberdorf_itc.acs.reader.FeigProtocol` (INFO). Debug only. |
| `MQTT_SERVER` / `MQTT_PORT` | `localhost` / `1883` | |
| `MQTT_TLS`, `MQTT_CACERT_FILE`, `MQTT_TLS_INSECURE` | `false`, system, `false` | insecure = hostname verification off (+ WARN log); never global `SSLContext.setDefault` |
| `MQTT_CLIENT_ID`, `MQTT_USERNAME`, `MQTT_PASSWORD[_FILE]` | – | |
| `MQTT_QOS` / `MQTT_RETAIN` | `1` / `false` | |
| `MQTT_TOPIC_PREFIX` | – | **required** |
| `LDAP_SERVER` / `LDAP_PORT` / `LDAP_TLS` | `localhost` / `389` / `false` | TLS with `LDAP_CACERT_FILE`; no trust-all |
| `LDAP_USERDN`, `LDAP_PASSWORD[_FILE]` | – | required |
| `LDAP_BASEDN_ENTRY_POINTS`, `LDAP_BASEDN_TRANSPONDERS`, `LDAP_BASEDN_USERS`, `LDAP_BASEDN_ACCESS_ROLES`, `LDAP_BASEDN_ACCESS_RULES` | – | required; typo `…TRANPONDERS` fixed |
| `ACS_NOTIFICATION_DEFAULT` | `true` | D8 (legacy `SMTP_SEND_MAIL_BY_DEFAULT`) |
| `ACS_BROKER_ID` | – (off) | D13; matched against `oitcACSBrokerID`; format `^[A-Za-z0-9._-]{1,64}$` |
| `FEIG_READER_RESET_ON_STARTUP` | `true` | D13; `false` = only [0x66] read reader info |
| `FEIG_READER_HOST_TIMEOUT_SECONDS` | `5` | D13; TCP connect + receive timeout per host-mode command |
| `PROMETHEUS_LISTENER_ADDR` / `_PORT` | `0.0.0.0` / `8080` | |
| `TZ` | `UTC` | used for rule evaluation and timestamps; production `Europe/Berlin` |
| `LOG_LEVEL` | `info` | `log4j2.xml`: `${env:LOG_LEVEL:-info}` (root logger) |
| `LOG_LEVEL_ACS` | `LOG_LEVEL` | `log4j2.xml`: logger `de.oberdorf_itc.acs`, `${env:LOG_LEVEL_ACS:-${env:LOG_LEVEL:-info}}` |

Removed:

- `FEIG_NOTIFY_INVENTORY_TIMEOUT`, `FEIG_NOTIFY_WAITING_FOR_ACK`, `FEIG_NOTIFY_KEEP_ALIVE`, `FEIG_BRM_TABLE_SIZE`, `FEIG_ISO_TABLE_SIZE` (FEDM 4.x only).
- `LDAP_FILTER_*` (D10).
- `MQTT_PROTOCOL_VERSION`: Paho mqttv3 supports 3.1/3.1.1 only.

Configuration is a typed, immutable object built from an injected `Map<String,String>` (testable). Missing required values → fail fast at startup with a clear message.

---

## 9. Security requirements

- No secrets, hash inputs or card hashes in logs (any level). Card `user_id` at DEBUG at most.
- LDAP filters via `Filter.createEqualityFilter` / `Filter.encodeValue`; DN parsing via `DN`.
- TLS: validate certificates; no trust-all for LDAP; MQTT insecure mode only explicit + WARN.
- Fail closed (D9); no `System.exit` inside request processing.
- Validate all external input (IP, UID, card data) before use (topics, filters, logs).
- Bounded executor/queue for request processing (no unbounded thread creation like legacy `new Thread` per event).
- Container image: run as non-root. FEIG native libs are proprietary → private registry only (O8).

---

## 10. Known defects in the current `development` branch

1. `MqttPublisher.connect()`: local `MqttClient mqttClient` shadows the field → `publish()` always throws `IllegalStateException`.
2. `PropertiesFromEnvironment.readFiles()`: `key != "MQTT_CACERT_FILE"` compares references → the CA file is read as a secret.
3. TRACE logging prints `{name}={value}` incl. passwords; `log4j2.xml` root level `trace`.
4. `MQTT_TLS_INSECURE` sets an IBM property that Paho ignores; `SSLContext.setDefault()` changes JVM-global state.
5. `LDAP_FILTER_TRANSPONDERS` default uses `objectclass=ipHost` (wrong); typo `LDAP_BASEDN_TRANPONDERS`.
6. `pom.xml`: no JUnit engine/Surefire → tests never run; `${jdk.version}` undefined in compiler config; `unboundid-ldapsdk-minimal-edition 3.2.1` heavily outdated.
7. `JsonUtil.escape()` does not escape control characters `< 0x20`.
8. Static mutable state (`PropertiesFromEnvironment`, metrics map).

Legacy v2 code (for reference only): string-concatenated LDAP filters (injection), `TrustAllTrustManager`, secrets at TRACE, `System.exit` on LDAP errors, one new thread per event.

---

## 11. Implementation plan

Small steps. Each step ends with green `mvn verify`.

| Step | Content | Acceptance |
|---|---|---|
| 1 | Foundation: fix `pom.xml` (compiler, Surefire, JUnit 5 engine, Mockito, current UnboundID, drop unused FEIG deps), typed config + `_FILE`, `log4j2.xml` with `LOG_LEVEL`, `BrokerMetrics` class, MQTT fixes (§10 #1, #4), JSON escaping, records for events | Unit tests: config (defaults/types/required/`_FILE`/no secret in `toString`), JSON escaping, MQTT publisher with mocked `IMqttClient` (topic, QoS, retain, metrics, IP validation) |
| 2 | LDAP repository (UnboundID connection pool, TLS, timeouts, escaped filters, DN checks, exactly-one semantics) | Integration tests with UnboundID `InMemoryDirectoryServer` + `oitc-desfire.schema`/`oitc-acs.schema` + synthetic LDIF |
| 3 | Domain: `CardData` parser, `HashVerifier`, `RuleEvaluator`, `AccessDecisionService` (reason codes, warnings) | Unit tests incl. boundaries, inverted time frame, ISO week parity across year change, missing role/rule, multi-valued uid |
| 4 | FEIG adapter (`ReaderModule` wrapper behind an interface, executor hand-off, keep-alive watchdog, connect/disconnect) | Compiles in CI; manual test against CPR50 (O1–O3) |
| 5 | Wiring & ops: `AcsBroker` main, shutdown order, Containerfile (native libs, `java.library.path`, `--enable-native-access=ALL-UNNAMED`, non-root), README, update docs (`dit.ldif` OU, MQTT schema if O4 changes it) | End-to-end test with reader, LDAP, Mosquitto |
| 6 | DIT and schema rename `Access Points → Entry Points`. One coordinated change across broker + `acs.documentation` + production LDAP, see migration plan below. | Broker boots against the migrated LDAP; `LdapBaseDnValidator` reports all five base DNs OK; integration tests remain green. |

### Step 6 migration plan (OU + schema rename)

The broker, the `acs.documentation` repo, and the production LDAP all have to agree on the new naming before any single component is flipped. The sequence that keeps every component bootable at every point in time:

1. **Design + documentation (code‑only commit).**
   Update `v3-design.md` §5 (done) and the sample `dit.ldif` to use the target names. Nothing deployable changes yet.

2. **Schema update, broker‑side compatibility.**
   Update `oitc-acs.schema` under `doc/` **and** `src/test/resources/ldap/` to carry **both** names as aliases (OpenLDAP `NAME ( 'oitcACSEntryPointRules' 'oitcACSAccesPointRules' )` for the attribute, same for the object class). Push the dual‑name schema into the production LDAP. Existing entries keep working because the old names are still aliases; new entries can use either name.

3. **Broker code update.**
   Change `LdapService.ENTRY_POINT_ATTRS`, the `objectClass` filter in `findEntryPointByIp`, the `EntryPoint` record javadoc, and the test LDIF fixtures to the new names. The dual‑alias schema from step 2 means LDAP still answers both — no production outage.

4. **Rename of existing directory entries.**
   `ldapmodify` the production entries: new OU `ou=Entry Points` under `ou=OITC Access Control System,…`, `modrdn`/`moddn` every entry point from the old OU to the new OU, swap attribute names in each entry, swap `objectClass` from `oitcACSAccessPointExtension` to `oitcACSEntryPointExtension`.

5. **Config switch.**
   Flip `LDAP_BASEDN_ENTRY_POINTS` (in `.envrc` and any deployed env) to the new OU. Restart the broker and verify `LdapBaseDnValidator` + `/metrics`.

6. **Schema cleanup.**
   Remove the old aliases from `oitc-acs.schema` and push to production. Delete the obsolete OU.

Rolling back: at any step before 4, the broker still runs against the unchanged production LDAP; at step 4+ rollback requires reversing the entry rename, which is why steps 4 and 5 should happen in the same maintenance window.

---

## 12. Open items

| ID | Item | How to resolve |
|---|---|---|
| O1 | UID byte order: does `iddToHexString()` already match `oitcTransponderID`, or must it be reversed (legacy)? | Hardware test; set `FEIG_UID_REVERSE_BYTES` default accordingly |
| O2 | Reader IP per event with several readers on one listener (`onConnect` vs. `currentConnector()`) | Hardware test with two readers; fallback: one listener port per reader |
| O3 | Exact `dataBlocks()` content (block size/count, padding) | Hardware test; log length + block count at DEBUG (never content) |
| O4 | AccessEvent for denied events without resolved owner violates the schema (`user_dn` pattern, `user_display_name` minLength) | Decide: relax schema (nullable/optional fields) or publish denied events on a separate topic |
| O5 | Broker-level status (startup/shutdown, LDAP down) has no topic | Proposal: `{prefix}/broker/status` with StatusEvent schema |
| O6 | Reader configuration for v3: CFG0 crypto off, CFG11 TR-DATA (SNR + DB), DESFire file settings, CFG49 destination host/port `10005`, CFG41 keep-alive interval | Document the reader config (ISOStart XML) in the documentation repo |
| O7 | Publish every keep-alive as status or only state changes? | Decide; avoid topic flooding |
| O8 | Distribution of FEIG native libs/JARs in the container image (license) | Clarify with FEIG; private registry |
| O9 | Reader source IP vs. `ipHostNumber`: the test reader's notifications arrive from `192.168.57.10`, its entry point has `ipHostNumber: 10.49.71.10`. Host-mode init uses the LDAP address, the access decision looks up the source IP. | Clarify NAT/routing; both must resolve to the same entry point |
| O10 | The CPR50 sends `[0x22]` in the standard protocol, which SDK 7.3.0 rejects ("INVALID PROTOCOL"); keep-alives come in the advanced protocol. Advanced host-mode connect and CPU reset via ISOStart+ did not change this. D13 restores the legacy start sequence as a further test. | Hardware test with D13; FEIG support case open. If D13 does not help: own notification parser for the standard protocol |

---

## 13. Test data

- Never commit production LDIF/backups. Add `*.ldif` (except `src/test/resources/**`) to `.gitignore`.
- Synthetic fixtures with fictitious names, dates and secrets. Cover:
  - multi-valued `uid`
  - user without role
  - transponder without owner
  - inactive transponder
  - role without role entry
  - rule without rule entry
  - all rule attribute types
