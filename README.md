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
| `{PREFIX}/entrypoints/{readerIp}/status`            | `StatusEvent` (info/warning/error) |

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
| `service_info`                        | `version, author, status, timezone` |

## Configuration reference

The authoritative list is [`doc/v3-design.md`](doc/v3-design.md) §8. Every
value may also be supplied via a `{NAME}_FILE` variant for secret delivery
through Docker/Kubernetes volumes.

Required env vars (no default):

- `MQTT_TOPIC_PREFIX`
- `LDAP_USERDN`, `LDAP_PASSWORD` (or `LDAP_PASSWORD_FILE`)
- `LDAP_BASEDN_ENTRY_POINTS`, `LDAP_BASEDN_TRANSPONDERS`, `LDAP_BASEDN_USERS`,
  `LDAP_BASEDN_ACCESS_ROLES`, `LDAP_BASEDN_ACCESS_RULES`

Common overrides:

- `FEIG_LISTENER_ADDR`, `FEIG_LISTENER_PORT`, `FEIG_UID_REVERSE_BYTES`,
  `FEIG_KEEPALIVE_TIMEOUT_SECONDS`
- `MQTT_SERVER`, `MQTT_PORT`, `MQTT_TLS`, `MQTT_CACERT_FILE`, `MQTT_QOS`,
  `MQTT_RETAIN`, `MQTT_CLIENT_ID`, `MQTT_USERNAME`, `MQTT_PASSWORD`
- `LDAP_SERVER`, `LDAP_PORT`, `LDAP_TLS`, `LDAP_CACERT_FILE`,
  `LDAP_CONNECTION_POOL_SIZE`, `LDAP_CONNECT_TIMEOUT_SECONDS`,
  `LDAP_RESPONSE_TIMEOUT_SECONDS`
- `ACS_NOTIFICATION_DEFAULT`
- `PROMETHEUS_LISTENER_ADDR`, `PROMETHEUS_LISTENER_PORT`
- `TZ`, `LOG_LEVEL`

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
