/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.localobservability;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.jboss.as.server.deployment.Services;
import org.jboss.dmr.ModelNode;
import org.junit.jupiter.api.Test;

/** Verifies capture for both metric producers and the deployment boundary on management reads. */
final class CaptureServiceTest {
    private static final AttributeKey<String> DEPLOYMENT_NAME = AttributeKey.stringKey("deployment.name");

    /** Confirms reads honor deployment identity, source, and limit for both telemetry producers. */
    @Test
    void readsMetricsBySourceAndAuthorizedScope() {
        String runtimeName = "orders.ear";
        CompositeMeterRegistry composite = new CompositeMeterRegistry();
        try (CaptureService capture = new CaptureService();
             SdkMeterProvider provider = SdkMeterProvider.builder()
                     .setResource(resource(Services.deploymentUnitName(runtimeName).getCanonicalName()))
                     .registerMetricReader(PeriodicMetricReader.builder(capture).setInterval(Duration.ofHours(1)).build())
                     .build()) {
            composite.add(capture.micrometerRegistry());
            composite.counter("app.counter", "WF_DEPLOYMENT", runtimeName).increment(3);
            composite.counter("model.counter", "deployment", "orders-management").increment(4);
            composite.counter("server.counter", "deployment", "").increment(5);
            composite.counter("other.counter", "WF_DEPLOYMENT", "other.ear").increment(6);
            composite.timer("app.timer", "WF_DEPLOYMENT", runtimeName).record(10, TimeUnit.MILLISECONDS);
            AtomicInteger brokenGauge = new AtomicInteger();
            Gauge.builder("broken.gauge", brokenGauge, ignored -> {
                throw new IllegalStateException("measurement failed");
            }).strongReference(true).register(composite);
            provider.get("app").counterBuilder("otel.counter").build().add(2);
            capture.sampleMicrometer();
            assertTrue(provider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess());

            List<ModelNode> application = capture.read("metrics", "orders-management", runtimeName, null, 20)
                    .get("samples").asList();
            assertEquals(Set.of("app.counter", "app.timer", "model.counter", "otel.counter"), names(application));
            assertTrue(application.stream().allMatch(sample -> sample.get("deployment").asString().equals("orders-management")));
            assertEquals(Set.of("app.counter", "app.timer", "model.counter"), names(capture
                    .read("metrics", "orders-management", runtimeName, "micrometer", 20).get("samples").asList()));
            assertEquals(Set.of("server.counter"), names(capture.read("metrics", null, null, null, 20).get("samples").asList()));
            ModelNode otel = capture.read("metrics", "orders-management", runtimeName, "opentelemetry", 1)
                    .get("samples").asList().get(0);
            assertEquals("otel.counter", otel.get("name").asString());
            assertEquals(2.0, otel.get("value").asDouble());
            assertEquals(1, capture.read("metrics", "orders-management", runtimeName, null, 1).get("samples").asList().size());
        } finally {
            composite.close();
        }
    }

    /** Confirms top-level, nested and server spans remain in their respective deployment scopes. */
    @Test
    void readsOnlyTracesFromTheAuthorizedDeployment() {
        String runtimeName = "orders.ear";
        try (CaptureService capture = new CaptureService();
             SdkTracerProvider parentProvider = tracer(capture, Services.deploymentUnitName(runtimeName).getCanonicalName());
             SdkTracerProvider childProvider = tracer(capture, Services.deploymentUnitName(runtimeName, "rest.war").getCanonicalName());
             SdkTracerProvider foreignProvider = tracer(capture, Services.deploymentUnitName("orders.ear.extra").getCanonicalName());
             SdkTracerProvider serverProvider = SdkTracerProvider.builder().addSpanProcessor(capture).build()) {
            Span parent = parentProvider.get("test").spanBuilder("parent").startSpan();
            Span child = childProvider.get("test").spanBuilder("child")
                    .setParent(Context.root().with(parent)).startSpan();
            child.setStatus(StatusCode.ERROR);
            child.end();
            parent.end();
            foreignProvider.get("test").spanBuilder("foreign").startSpan().end();
            serverProvider.get("test").spanBuilder("server").startSpan().end();
            assertTrue(capture.forceFlush().join(5, TimeUnit.SECONDS).isSuccess());

            List<ModelNode> deployment = capture.read("traces", "orders-management", runtimeName, null, 10)
                    .get("samples").asList();
            assertEquals(List.of("parent", "child"), deployment.stream().map(sample -> sample.get("name").asString()).toList());
            assertEquals(deployment.get(0).get("span-id").asString(), deployment.get(1).get("parent-span-id").asString());
            assertEquals("ERROR", deployment.get(1).get("status").asString());
            assertEquals(Set.of("server"), names(capture.read("traces", null, null, null, 10).get("samples").asList()));
            assertTrue(capture.read("traces", "absent", "absent", null, 10).get("samples").asList().isEmpty());
        }
    }

    /** Checks the capture store bounds its retained payloads and gives callers independent copies. */
    @Test
    void retainsTelemetryWithinAgeAndCapacityLimits() {
        AtomicLong nanos = new AtomicLong();
        RecentTelemetryStore store = new RecentTelemetryStore(Duration.ofNanos(20), 2, 4, nanos::get);
        byte[] input = { 1, 2 };
        assertTrue(store.append(input));
        input[0] = 9;
        List<byte[]> snapshot = store.snapshot();
        assertArrayEquals(new byte[] { 1, 2 }, snapshot.get(0));
        snapshot.get(0)[0] = 8;
        assertArrayEquals(new byte[] { 1, 2 }, store.snapshot().get(0));

        assertTrue(store.append(new byte[] { 3 }));
        assertTrue(store.append(new byte[] { 4 }));
        assertEquals(2, store.snapshot().size());
        assertTrue(store.append(new byte[] { 5, 6, 7, 8 }));
        assertFalse(store.append(new byte[5]));
        assertArrayEquals(new byte[] { 5, 6, 7, 8 }, store.snapshot().get(0));
        assertEquals(4, store.droppedEntries());

        nanos.set(20);
        assertTrue(store.snapshot().isEmpty());
        assertTrue(store.append(new byte[4]));
        assertEquals(4, store.droppedEntries());
    }

    /**
     * Creates the resource stamped by WildFly for a deployment provider.
     *
     * @param deployment the canonical deployment service name
     * @return the resource used during export
     */
    private static Resource resource(String deployment) {
        return Resource.create(Attributes.of(DEPLOYMENT_NAME, deployment));
    }

    /**
     * Creates a tracer provider that sends spans through the real local capture processor.
     *
     * @param capture the local processor
     * @param deployment the canonical deployment service name
     * @return the configured provider
     */
    private static SdkTracerProvider tracer(CaptureService capture, String deployment) {
        return SdkTracerProvider.builder().setResource(resource(deployment)).addSpanProcessor(capture).build();
    }

    /**
     * Extracts the distinct signal names in a management reply for membership checks.
     *
     * @param samples the management reply's samples
     * @return the names found in the reply
     */
    private static Set<String> names(List<ModelNode> samples) {
        return samples.stream().map(sample -> sample.get("name").asString()).collect(Collectors.toSet());
    }
}
