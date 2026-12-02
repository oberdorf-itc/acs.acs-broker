# acs.acs-broker

OITC Access Control System — ACS Broker.

A small Java service that listens for Notification Mode events from FEIG
CPR50.10 RFID readers, validates the transponder (card data + hash) against
LDAP, and publishes the access decision to MQTT for downstream services
(door relay, reader notification, mail). Prometheus metrics are exposed over
HTTP.

The design is documented in [`doc/v3-design.md`](doc/v3-design.md).

## Architecture

```text
FEIG CPR50.10 ──TCP:10005──▶ ReaderMessageServer ──▶ MessageHandler ──┐
                                      │                                ▼
                                      ▼                        AccessDecisionService
                              KeepAliveWatchdog ──▶ MQTT          │
                                                     │             ├─▶ CardData + HashVerifier
                                                     ▼             └─▶ RuleEvaluator
                                                 StatusEvent              │
                                                                          ▼
                                                                      LdapService
                                                                          │
                                                                          ▼
                                                                        LDAP
```

## Requirements

- Java 25
- Maven 3.9.9
- The FEIG proprietary JARs under `libs/` installed into the local Maven repo
- The FEIG native shared libraries under `libs/7.3.0/` with versioned symlinks
- An MQTT broker (Eclipse Mosquitto is tested)
- An LDAP server with the OITC schemas loaded (`doc/oitc-desfire.schema`,
  `doc/oitc-acs.schema`)

`.tool-versions` pins the Java and Maven versions and works with
[`asdf`](https://asdf-vm.com/).

### Runtime glibc / libstdc++ requirements

The FEIG native libraries under `libs/7.3.0/` are compiled against a recent
glibc/libstdc++ pair. At runtime the host (or container base image) must
provide at least:

| Component | Minimum version | Reason |
| --- | --- | --- |
| glibc | `2.34` | `libfedm.so.7` and `libfeisp.so.1` call symbols introduced in `GLIBC_2.33` and `GLIBC_2.34` |
| libstdc++ | `GLIBCXX_3.4.30` | `libfedm4j.so.7.3.0` and `libfeisp.so.1` were built with gcc 12+ |

Practical distribution matrix:

| Distro | glibc | libstdc++ | Runs FEIG? |
| --- | --- | --- | --- |
| Ubuntu 20.04 LTS | 2.31 | `GLIBCXX_3.4.28` | **no** |
| Debian 11 (bullseye) | 2.31 | `GLIBCXX_3.4.28` | **no** |
| Ubuntu 22.04 LTS | 2.35 | `GLIBCXX_3.4.30` | yes |
| Debian 12 (bookworm) | 2.36 | `GLIBCXX_3.4.30` | yes |
| Ubuntu 24.04 LTS | 2.39 | `GLIBCXX_3.4.33` | yes |
| Ubuntu 26.04 LTS | 2.43 | `GLIBCXX_3.4.35` | yes |
| Alpine 3.x (musl) | n/a (musl libc) | — | **no** (FEIG libs are glibc-only) |

Quick self-check on the host or in a container:

```bash
ldd --version | head -1
strings /lib/x86_64-linux-gnu/libstdc++.so.6 | grep -oE 'GLIBCXX_[0-9.]+' | sort -V | tail -1
```

If the host is too old to meet these requirements, run the broker from the
provided Docker image instead (see the [Container image](#container-image)
section below). The runtime stage of the Dockerfile uses
`eclipse-temurin:25-jre` on top of an Ubuntu base that already ships the
necessary libraries.

The JVM also needs the symlinked `.so` files on two search paths at once —
`java.library.path` for the initial `System.loadLibrary("fedm4j")` call, and
`LD_LIBRARY_PATH` for the transitive `NEEDED` entries of the FEIG libraries
(they have no `RPATH`). The repo's `.envrc` and the container `ENTRYPOINT`
set both; when running by hand, make sure your shell exports:

```bash
export LD_LIBRARY_PATH="$PWD/libs/7.3.0${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
```

### Build-host kernel considerations

Building the container image on a host with a Linux kernel older than
**5.9** (e.g. Ubuntu 20.04 kernel 5.4) runs into `ENOSYS` errors from
`openat2` / `faccessat2` / `close_range` when the build-stage base image
uses a modern glibc. The Dockerfile sidesteps this by using an Alpine-based
Maven image (`maven:3-eclipse-temurin-25-alpine`) for the build stage —
musl libc never reaches for those syscalls. The runtime stage keeps its
glibc base image as required by the FEIG libraries; the runtime stage does
not run `tar`, so it is unaffected.

## First-time setup

```bash
# Install the FEIG JARs into ~/.m2
bash libs/7.3.0/installToMavenRepo.bash

# Create versioned symlinks for the native libs
cd libs/7.3.0 && bash createSymlinks.bash && cd -
```

## Build

```bash
cd acs-broker
mvn verify
```

- `mvn test` runs the unit tests.
- `mvn verify` additionally runs integration tests (Failsafe), including the
  `LdapServiceIT` test that spins up an UnboundID `InMemoryDirectoryServer`
  with the OITC schemas and synthetic fixtures under
  `src/test/resources/ldap/`.

## Run locally

Configuration is purely environment-driven. The repo ships an `.envrc` with
values for the development LDAP + MQTT and a `.secrets/` directory used by
the `_FILE`-suffixed variables. With [`direnv`](https://direnv.net/) the
variables are loaded automatically.

```bash
cd acs-broker && mvn package
java -Djava.library.path=../libs \
     --enable-native-access=ALL-UNNAMED \
     -cp "target/acs-broker-*.jar:target/dependency/*" \
     de.oberdorf_itc.acs.AcsBroker
```

The broker logs its listener addresses on startup. Reader notifications are
accepted on `FEIG_LISTENER_ADDR:FEIG_LISTENER_PORT`
(defaults `0.0.0.0:10005`); Prometheus metrics are served on
`http://PROMETHEUS_LISTENER_ADDR:PROMETHEUS_LISTENER_PORT/metrics`.

## Container image

```bash
docker build -t acs-broker:latest .
```

The image bundles the FEIG native libs under `/opt/acs-broker/libs`, runs as
a dedicated non-root user (`uid=10001`), and exposes ports `10005/tcp`
(reader) and `8080/tcp` (metrics). Mount secrets at `/secrets` and point the
`_FILE` variables there.

```bash
docker run --rm \
  -p 10005:10005 -p 8080:8080 \
  -v "$PWD/.secrets:/secrets:ro" \
  -e MQTT_SERVER=mqtt.example.com \
  -e MQTT_PASSWORD_FILE=/secrets/mqtt_password \
  -e LDAP_SERVER=ldap.example.com \
  -e LDAP_USERDN='uid=Access Control Server,ou=Technical Accounts,dc=example,dc=com' \
  -e LDAP_PASSWORD_FILE=/secrets/ldap_password \
  -e LDAP_BASEDN_ENTRY_POINTS='ou=Access Points,ou=OITC Access Control System,dc=example,dc=com' \
  -e LDAP_BASEDN_TRANSPONDERS='ou=Transponders,ou=OITC Access Control System,dc=example,dc=com' \
  -e LDAP_BASEDN_USERS='ou=Users,dc=example,dc=com' \
  -e LDAP_BASEDN_ACCESS_ROLES='ou=Access Roles,ou=OITC Access Control System,dc=example,dc=com' \
  -e LDAP_BASEDN_ACCESS_RULES='ou=Access Rules,ou=OITC Access Control System,dc=example,dc=com' \
  -e MQTT_TOPIC_PREFIX=my-site/oitc-acs \
  acs-broker:latest
```

## MQTT topics

| Topic                                               | Payload                     |
| --------------------------------------------------- | --------------------------- |
| `{PREFIX}/entrypoints/{readerIp}/access`            | `AccessEvent` (granted/denied) |
| `{PREFIX}/entrypoints/{readerIp}/status`            | `StatusEvent` (info/warning/error) per reader |
| `{PREFIX}/general/status`                           | `StatusEvent` for broker-wide lifecycle events (`broker-started`, `broker-stopped`) |

The reader IP is validated as IPv4 before being used in a topic so it can
never contain MQTT wildcards or path separators. See
[`doc/v3-design.md`](doc/v3-design.md) §7 for the full payload schema.

## Metrics

Prometheus counters exposed at `/metrics`:

| Metric                                | Labels         |
| ------------------------------------- | -------------- |
| `mqtt_messages_sent`                  | —              |
| `mqtt_messages_sent_access_granted`   | `entrypoint_ip` |
| `mqtt_messages_sent_access_denied`    | `entrypoint_ip` |
| `acs_access_granted`                  | `entrypoint_ip` |
| `acs_access_denied`                   | `entrypoint_ip` |
| `reader_notification_events`          | `entrypoint_ip` |
| `reader_host_init`                    | `entrypoint_ip, result` (`ok`, `failed`, `skipped`) |
| `service_info`                        | `version, author, status, timezone` |

## Configuration reference

Every setting is supplied through environment variables. The authoritative
list lives in [`doc/v3-design.md`](doc/v3-design.md) §8; the tables below
mirror the current code in
[`ConfigLoader`](acs-broker/src/main/java/de/oberdorf_itc/acs/config/ConfigLoader.java)
and [`BrokerConfig`](acs-broker/src/main/java/de/oberdorf_itc/acs/config/BrokerConfig.java).

Column meanings:

- **Required** — `yes` means the broker refuses to start if the variable is
  unset; `no` means the default applies.
- **Default** — applied when the variable is unset or unparsable; blank
  cells mean "no default, value is optional and stays empty".
- Secret variables (`MQTT_PASSWORD`, `LDAP_PASSWORD`) also accept a
  `{NAME}_FILE` form: when set, the file's contents are read and used as the
  value. This is the Docker/Kubernetes secret delivery pattern.

### FEIG reader (notification mode)

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `FEIG_LISTENER_ADDR` | no | `0.0.0.0` | Bind address for the FEIG TCP listener. |
| `FEIG_LISTENER_PORT` | no | `10005` | Bind port for the FEIG TCP listener (reader CFG49 destination). |
| `FEIG_TCP_KEEPALIVE` | no | `true` | Enables TCP keep-alive on the listener socket (`ListenerParam.tcpKeepAlive`). |
| `FEIG_NOTIFY_ACK` | no | `true` | Sends the 0x32 acknowledgement to every 0x22 BrmEvent (SDK default is `false`). |
| `FEIG_BRM_QUEUE_MAX` | no | `255` | Maximum BRM queue depth inside the SDK (`brm().setQueueMaxItemCount`). |
| `FEIG_UID_REVERSE_BYTES` | no | `true` | Reverses the byte order of the UID from `iddToHexString()` before canonicalisation. Provisional default, see design O1. |
| `FEIG_KEEPALIVE_TIMEOUT_SECONDS` | no | `120` | After this many seconds without a keep-alive the watchdog emits an `error` StatusEvent. Must exceed the reader's CFG41 interval. |
| `FEIG_KEEPALIVE_SUMMARY_INTERVAL_SECONDS` | no | `300` | How often the watchdog emits a `reader-heartbeat` info StatusEvent per reader, carrying the count of keep-alives received since the last report. Prevents the status topic from being flooded when the reader cycles its TCP connection on every keep-alive (design O7). |
| `FEIG_SDK_TRACE` | no | – (off) | Enables the FEIG SDK's internal trace (`TraceLogManager`). Comma-separated list of `feisp-communication` (raw protocol frames), `feisp-manager` (connection/listener handling), `feisp-error`, `fedm-trace` (SDK calls), `fedm-error`; `all` enables everything. Written by the native library directly to stdout, not through log4j. Debugging only — affects performance. |
| `FEIG_SDK_TRACE_PATH` | no | – (stdout) | Write the SDK trace to this path instead of stdout (`TraceLogParameter.setLogToFile`). |
| `FEIG_PROTOCOL_LOG` | no | `false` | Enables the SDK protocol log (`ReaderModule.log()`, all frames exchanged with the reader). Entries are forwarded to the logger `de.oberdorf_itc.acs.reader.FeigProtocol` at INFO. Debugging only. |

### Reader host-mode initialization (startup)

Before the notification listener starts, the broker connects to every reader whose entry point carries `oitcACSBrokerID = ACS_BROKER_ID`, reads the reader info ([0x66]) and sends a CPU reset ([0x63]), like the legacy server (design D13). Only entry points with exactly one IPv4 `ipHostNumber` and `oitcACSReaderCommunicationEncrypted: FALSE` are contacted; the port comes from `oitcACSReaderHostModeTCPPort` (default `10001`). Failures are logged, counted in `reader_host_init` and published as `warning` StatusEvent; they never stop the broker.

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `ACS_BROKER_ID` | no | – (off) | ID of this broker, matched against `oitcACSBrokerID` of the entry points. Not set = no host-mode initialization. Format `^[A-Za-z0-9._-]{1,64}$`. |
| `FEIG_READER_RESET_ON_STARTUP` | no | `true` | Send the [0x63] CPU reset. `false` only reads the reader info. |
| `FEIG_READER_HOST_TIMEOUT_SECONDS` | no | `5` | TCP connect and receive timeout per host-mode command. |

### MQTT publisher

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `MQTT_SERVER` | no | `localhost` | MQTT broker host. |
| `MQTT_PORT` | no | `1883` | MQTT broker port. |
| `MQTT_TLS` | no | `false` | Switches the client to `ssl://`. |
| `MQTT_CACERT_FILE` | no |  | Path to a PEM file with trusted CA certificates. When set, used as the trust store for the TLS handshake. |
| `MQTT_TLS_INSECURE` | no | `false` | Disables TLS hostname verification. Emits a `WARN` log entry at startup. Do not use in production. |
| `MQTT_CLIENT_ID` | no |  | Fixed MQTT client ID. Auto-generated if unset. |
| `MQTT_USERNAME` | no |  | Username for MQTT basic auth. |
| `MQTT_PASSWORD` | no |  | Password for MQTT basic auth. Prefer the `_FILE` variant. |
| `MQTT_PASSWORD_FILE` | no |  | File containing the MQTT password. Takes precedence over `MQTT_PASSWORD`. |
| `MQTT_QOS` | no | `1` | QoS level for every published message. |
| `MQTT_RETAIN` | no | `false` | Sets the retain flag on every published message. |
| `MQTT_TOPIC_PREFIX` | **yes** |  | Topic prefix: `{PREFIX}/entrypoints/{readerIp}/access\|status`. |

### LDAP repository

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `LDAP_SERVER` | no | `localhost` | LDAP host. |
| `LDAP_PORT` | no | `389` | LDAP port (use `636` for TLS). |
| `LDAP_TLS` | no | `false` | Uses TLS instead of plain LDAP. Requires `LDAP_CACERT_FILE` (no trust-all). |
| `LDAP_CACERT_FILE` | no |  | Path to a PEM file with trusted CA certificates for LDAP TLS. |
| `LDAP_USERDN` | **yes** |  | Bind DN for the broker. Design requirement: `uid=Access Control Server,ou=Technical Accounts,…`. |
| `LDAP_PASSWORD` | **yes** |  | Password for the bind DN. Prefer the `_FILE` variant. |
| `LDAP_PASSWORD_FILE` | no |  | File containing the LDAP password. Takes precedence over `LDAP_PASSWORD`. |
| `LDAP_CONNECTION_POOL_SIZE` | no | `4` | Size of the UnboundID connection pool. |
| `LDAP_CONNECT_TIMEOUT_SECONDS` | no | `5` | TCP connect timeout for new LDAP connections. |
| `LDAP_RESPONSE_TIMEOUT_SECONDS` | no | `10` | Response timeout applied to every LDAP search (and as `SearchRequest.timeLimitSeconds`). |
| `LDAP_BASEDN_ENTRY_POINTS` | **yes** |  | Base DN for entry-point (`ipHost` + `oitcACSAccessPointExtension`) lookups. |
| `LDAP_BASEDN_TRANSPONDERS` | **yes** |  | Base DN for transponder (`oitcTransponder` + `oitcACSTransponderExtension`) lookups. |
| `LDAP_BASEDN_USERS` | **yes** |  | Base DN for user (`inetOrgPerson` + `oitcACSUserExtension`) lookups. Owner DNs are rejected if they do not sit below this subtree. |
| `LDAP_BASEDN_ACCESS_ROLES` | **yes** |  | Base DN for role (`organizationalRole` + `oitcACSRoleExtension`) lookups. |
| `LDAP_BASEDN_ACCESS_RULES` | **yes** |  | Base DN for rule (`oitcACSAccessLimitation`) lookups. |

### ACS behaviour

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `ACS_NOTIFICATION_DEFAULT` | no | `true` | Fallback value for the `notification` field of the AccessEvent when the granting role's `oitcACSSendMailNotification` is absent or the decision is denied (design D8). |

### Prometheus exporter

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `PROMETHEUS_LISTENER_ADDR` | no | `0.0.0.0` | Bind address for the `/metrics` HTTP server. |
| `PROMETHEUS_LISTENER_PORT` | no | `8080` | Bind port for the `/metrics` HTTP server. |

### General

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `TZ` | no | `UTC` | Timezone for timestamps and rule evaluation. Production uses `Europe/Berlin`. |
| `LOG_LEVEL` | no | `info` | Log level for the root logger (`log4j2.xml` reads `${env:LOG_LEVEL:-info}`), i.e. for third-party libraries and — unless `LOG_LEVEL_ACS` is set — for the broker itself. Accepts `trace`, `debug`, `info`, `warn`, `error`. |
| `LOG_LEVEL_ACS` | no | value of `LOG_LEVEL` | Log level for the broker's own code (`de.oberdorf_itc.acs.*`). Use e.g. `LOG_LEVEL_ACS=trace` to debug the broker without Paho/UnboundID debug output. |
| `TMPDIR` | no | `/tmp` (falls back to the JVM `java.io.tmpdir`) | Directory used by the MQTT persistence layer for in-flight messages. |

## Troubleshooting with debug / trace logging

Raise the broker's own log level without enabling third-party debug output:

```bash
LOG_LEVEL_ACS=debug   # one summary line per reader notification, decision steps, LDAP searches
LOG_LEVEL_ACS=trace   # additionally: every FEIG event, BRM item details, rule evaluation, LDAP entries, MQTT payloads
```

What to look for when transponders are read but nothing arrives:

| Log line (logger) | Meaning |
| --- | --- |
| `Reader connected: <ip>:<port>` / `Reader disconnected: <ip>` (`FeigSdkReaderAdapter`, DEBUG) | TCP connections of the reader. Missing → the reader does not reach `FEIG_LISTENER_ADDR:PORT`. |
| `onNewRequest: reader=<ip>, queued events=…` / `onNewRequest done: …` (DEBUG) | A notification was received and drained, with counts of dispatched / dropped / invalid items. |
| `Ignoring unsupported FEIG event type …` (WARN) | The reader sends a notification type the broker does not handle (e.g. `TagEvent`/0x2B instead of `BrmEvent`/0x22). |
| `Dropping transponder event with UID=…: no reader IP known` (WARN) | The notification arrived without a known connection (see `FEIG_SDK_TRACE=feisp-manager`). |
| `BrmItem … without valid data blocks` (DEBUG) | Reader config CFG11 does not include the data blocks. |
| `Card data rejected: …` (`CardData`, DEBUG) | Card payload is not `<user_id>,<md5>`. |
| `Decision DENIED: reason=…` (`AccessDecisionService`, DEBUG) | Final reason; the preceding DEBUG lines show which LDAP lookup failed. |

For the wire level, enable `FEIG_PROTOCOL_LOG=true` and/or `FEIG_SDK_TRACE=feisp-communication,feisp-manager`.

Secrets, hash inputs (owner `cn`, birthday, transponder secret) and card hashes are never logged at any level (design §9); LDAP attributes of that kind are shown as `<masked>`.

## Manual end-to-end test

1. Bring up Mosquitto on `1883` and an LDAP server loaded with the OITC
   schemas plus a copy of [`doc/dit.ldif`](doc/dit.ldif) adapted to your
   organisation. Add at least one entry point (`ipHost` with
   `ipHostNumber = <reader IP>`), one active transponder, its owner (with a
   matching `uid`), and one role/rule pair referenced by the entry point.
2. Point the CPR50 at the broker: CFG49 destination host = this machine's
   IP, port `10005`. Disable CFG0 crypto (plain notifications, see
   [`v3-design.md`](doc/v3-design.md) D2). Verify CFG11 TR-DATA includes the
   serial number and data block, and CFG41 keep-alive is enabled.
3. Start the broker (locally or via `docker run`). Subscribe to the topic
   `{PREFIX}/entrypoints/+/access` with `mosquitto_sub -v`.
4. Present a valid transponder. Expect a `granted` AccessEvent on the
   access topic; a `reader-connected` info StatusEvent appeared on first
   boot of the reader. Watch `acs_access_granted` increment on `/metrics`.
5. Present an inactive transponder. Expect a `denied` AccessEvent and
   `acs_access_denied` increment.
6. Unplug the reader, wait `FEIG_KEEPALIVE_TIMEOUT_SECONDS`. Expect a
   `keepalive-timeout` error StatusEvent, followed by `keepalive-restored`
   once reconnected.

Open items tracked in [`v3-design.md`](doc/v3-design.md) §12 (UID byte
reversal O1, multi-reader source IP O2, data block layout O3) need to be
verified against the physical reader before locking the defaults.

## Contributing / Security

See [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`SECURITY.md`](SECURITY.md).

## License

See [`LICENSE`](LICENSE).
