# syntax=docker/dockerfile:1.7

# -----------------------------------------------------------------------------
# Stage 1 — build
# -----------------------------------------------------------------------------
# Alpine (musl libc) base: musl does not reach for openat2/faccessat2/
# close_range, so the build works on hosts whose kernel is older than 5.9
# (e.g. Ubuntu 20.04, kernel 5.4). The official maven image also has Maven
# pre-installed, so we avoid the apt-get + curl + tar dance entirely.
# No exact 3.9.9 tag for JDK 25; 3.10.x is the current Maven 3 stable and
# compatible with every plugin we use.
FROM maven:3-eclipse-temurin-25-alpine AS build

# installToMavenRepo.bash has a #!/bin/bash shebang; Alpine ships ash only.
# hadolint ignore=DL3018
RUN apk add --no-cache bash

WORKDIR /src

# Pull FEIG JARs into the local Maven repo first, so a subsequent change to
# application sources does not invalidate this layer.
COPY libs/ ./libs/
RUN bash libs/7.3.0/installToMavenRepo.bash

# Build the jar.
COPY acs-broker/pom.xml ./acs-broker/pom.xml
# hadolint ignore=DL3003
RUN cd acs-broker && mvn -B -q dependency:go-offline
COPY acs-broker/src ./acs-broker/src
# hadolint ignore=DL3003
RUN cd acs-broker && mvn -B -q -DskipTests package

# -----------------------------------------------------------------------------
# Stage 2 — runtime
# -----------------------------------------------------------------------------
FROM eclipse-temurin:25-jre

LABEL site.local.program.name="acs-broker"
LABEL site.local.program.version="3.0.0"
LABEL org.opencontainers.image.source="https://github.com/oberdorf-itc/acs.acs-broker"
LABEL org.opencontainers.image.description="OITC Access Control System: ACS Broker"
LABEL org.opencontainers.image.licenses="Apache License, Version 2.0"

RUN groupadd -r acs -g 18693 \
 && useradd -r -u 18693 -g acs -m -d /home/acs -s /usr/sbin/nologin acs

WORKDIR /opt/acs-broker

# Jar + runtime deps (produced by the dependency plugin in the Maven build).
COPY --from=build /src/acs-broker/target/acs-broker-*.jar ./acs-broker.jar
COPY --from=build /src/acs-broker/target/dependency/ ./dependency/

# FEIG proprietary native libs. The .so symlinks have to exist at runtime so
# System.loadLibrary("fedm4j") can resolve the sonamed file.
COPY libs/7.3.0/ ./libs/
# hadolint ignore=DL3003
RUN cd libs && bash createSymlinks.bash

# Secrets are expected to be mounted at /secrets at run time (compose/k8s).
RUN mkdir -p /secrets && chown acs:acs /secrets

USER acs

ENV JAVA_LIBRARY_PATH=/opt/acs-broker/libs
# Linker search path for the FEIG .so's transitive deps: libfedm4j.so.7.3.0 declares
# NEEDED libfedm.so.7 and has no RPATH, so the Linux dynamic linker has to
# resolve the sibling .so files via LD_LIBRARY_PATH.
ENV LD_LIBRARY_PATH=/opt/acs-broker/libs
# TCP port the FEIG reader connects to (notification mode)
EXPOSE 10005/tcp
# Prometheus /metrics endpoint
EXPOSE 8080/tcp

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD /opt/java/openjdk/bin/java -cp /opt/acs-broker/dependency/* \
      -version >/dev/null 2>&1 || exit 1

# --enable-native-access=ALL-UNNAMED silences the JDK restricted-method warning
# that FEIG's System.loadLibrary triggers under Java 25.
ENTRYPOINT ["java", \
  "-Djava.library.path=/opt/acs-broker/libs", \
  "--enable-native-access=ALL-UNNAMED", \
  "-cp", "/opt/acs-broker/acs-broker.jar:/opt/acs-broker/dependency/*", \
  "de.oberdorf_itc.acs.AcsBroker"]
