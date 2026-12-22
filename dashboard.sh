#!/bin/bash

# 1. Install the server. The provisioning file enables halOP, local capture, Micrometer, and OpenTelemetry.

export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn clean install
~/local/galleon/bin/galleon.sh provision feature-pack/provision.xml \
  --dir=target/cazador-server

JAVA_OPTS="${JAVA_OPTS:-} -Djboss.stability=preview" \
  target/cazador-server/bin/jboss-cli.sh \
  --commands='embed-server,/subsystem=micrometer/registry=prometheus:add(context=/metrics),/subsystem=micrometer/registry=prometheus:write-attribute(name="security-enabled", value="false"),stop-embedded-server' || exit 1

# 2. Create a login. Choose Management User when prompted.
target/cazador-server/bin/add-user.sh

# 3. Start WildFly. These flags keep telemetry local for this setup.
target/cazador-server/bin/standalone.sh --stability=preview \
  -Dotel.metrics.exporter=none \
  -Dotel.traces.exporter=none \
  -Dotel.logs.exporter=none 

#4. Open halOP, sign in, and select Observability. Server metrics should appear within a few seconds. To see traces, send a request to an OpenTelemetry-instrumented deployment and select that deployment.

echo HalOP: http://localhost:9990/halop/
echo Prometheus metrics: http://localhost:9990/metrics
