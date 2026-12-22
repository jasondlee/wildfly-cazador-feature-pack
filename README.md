# Cazador

> **Experimental.** Everything about this project may change, including its working name, features, APIs, and setup.

Cazador adds an Observability page to WildFly's [HAL](https://github.com/hal/foundation) for troubleshooting one standalone WildFly server. Select the server or a deployment, chart recent metrics from Micrometer or OpenTelemetry, and open a trace to see its spans on a waterfall.

Filter meters by name or source, and click a chart to inspect its values and tags. The demo captures telemetry in WildFly so you can try it without setting up a collector.

The name "cazador" draws inspiration from [Jaeger project](https://www.jaegertracing.io/), the open source distributed tracing platform. *Jaeger* is based on the German word *Jäger* (“hunter”), and *Cazador* is the Spanish translation. 

## Get the source

Set `CAZADOR_REPO_URL` to the clone URL for this repository. Clone the three branches into sibling directories.

```sh
git clone --branch master "$CAZADOR_REPO_URL" cazador
git clone --branch wildfly-cazador https://github.com/jasondlee/wildfly.git wildfly-cazador
git clone --branch hal-cazador https://github.com/jasondlee/hal-foundation.git hal-foundation
```

The WildFly branch supplies the telemetry integration hooks. The HAL branch builds a halOP console with the Observability page. This repository builds the Cazador capture subsystem and its feature pack.

## Build the feature packs

Use JDK 25, Maven 3.9.9 or newer, and the Galleon CLI on your `PATH`. Set `JAVA_HOME` to your JDK 25 installation for building, provisioning, and running the demo. [Galleon documentation](https://docs.wildfly.org/galleon/)

Run these commands from the directory containing the three checkouts. Use the same local Maven repository for all of the builds so Galleon can resolve the resulting snapshots.

```sh
(cd wildfly-cazador && mvn -B -DskipTests install)

(
  cd hal-foundation
  mvn -B -N install
  mvn -B -f bom/pom.xml install
  mvn -B -P op,feature-pack \
    -Dversion.org.wildfly=43.0.0.Final-SNAPSHOT \
    -Dversion.org.wildfly.core=35.0.0.Beta5 \
    install
)

(
  cd cazador
  mvn -B install
  mvn -B -f feature-pack/pom.xml install
)
```

## Run the demo

From the directory containing the checkouts, provision a fresh server and create a login. Choose **Management User** when prompted. If `target/cazador-server` already contains an installation you want to keep, choose another server directory and use it for each command.

```sh
cd cazador

galleon.sh provision feature-pack/provision.xml --dir=target/cazador-server
target/cazador-server/bin/add-user.sh
target/cazador-server/bin/standalone.sh --stability=preview \
  -Dotel.metrics.exporter=none \
  -Dotel.traces.exporter=none \
  -Dotel.logs.exporter=none
```

Open the dashboard and sign in. Select **Server** and **All sources**, with the name filter empty. JVM metrics appear after the first capture. Click a card to expand the chart, hover over its readings, or open the **Data** tab. [Open Observability](http://localhost:9990/halop/observability)

To demonstrate the trace waterfall, deploy an OpenTelemetry-instrumented application, send it a request, then select the deployment in the dashboard.

## Capture

The `local-observability` layer enables local capture. Choose the `micrometer` layer, the `opentelemetry` layer, or both. OpenTelemetry capture includes SDKs created by WildFly for deployments with application-selected exporters. Existing metric filters, trace sampling, and configured exporters continue to apply.

For deployments that select exporters through MicroProfile Config, include the `microprofile-telemetry` layer and enable the deployment SDK with `otel.sdk.disabled=false`.

Capture retains up to 15 minutes, 8,192 records, and 4 MiB of serialized payload per signal. The display reports store capacity losses. The OpenTelemetry span processor also has its own bounded queue and can drop spans during bursts. Each chart shows the recent samples returned for the selected scope and source.

## Management access

The read operation uses WildFly management authorization. In RBAC mode telemetry is a sensitive operation, and deployment reads also require access to the deployment. A request with no deployment selects server-level data.

```text
/subsystem=local-observability:read-telemetry(signal=metrics,source=micrometer,limit=10)
/subsystem=local-observability:read-telemetry(signal=traces,deployment="example.war",limit=10)
```
## Gallery 

![Metrics Screenshot](metrics.png)
