# Cazador

Cazador adds an Observability page to halOP for troubleshooting one standalone WildFly server. Select the server or a deployment, chart recent metrics from Micrometer or OpenTelemetry, and open a trace to see its spans on a waterfall.

Follow the [build and provisioning guide](feature-pack/README.md) to assemble the capture feature pack and the modified halOP console. After starting the provisioned server, open `http://localhost:9990/halop/` and select **Observability**.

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
