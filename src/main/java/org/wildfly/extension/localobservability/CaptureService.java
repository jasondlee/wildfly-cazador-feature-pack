/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.localobservability;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Measurement;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Statistic;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.ExponentialHistogramBuckets;
import io.opentelemetry.sdk.metrics.data.ExponentialHistogramPointData;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.jboss.as.server.deployment.Services;
import org.jboss.dmr.ModelNode;

/** Captures local metrics and spans for the management console, independently from the configured exporters. */
final class CaptureService implements SpanProcessor, MetricExporter {
    private static final AttributeKey<String> OTEL_DEPLOYMENT = AttributeKey.stringKey("deployment.name");
    private static final String MICROMETER_DEPLOYMENT = "WF_DEPLOYMENT";
    private static final String DEPLOYMENT = "deployment";
    private static final String OPENTELEMETRY = "opentelemetry";
    private static final String MICROMETER = "micrometer";
    private static final String RUNTIME_SCOPE = "runtime-scope";
    private static final Duration RETENTION = Duration.ofMinutes(15);
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    private final RecentTelemetryStore metrics = new RecentTelemetryStore(RETENTION, MAX_ENTRIES, MAX_BYTES, System::nanoTime);
    private final RecentTelemetryStore traces = new RecentTelemetryStore(RETENTION, MAX_ENTRIES, MAX_BYTES, System::nanoTime);
    private final MeterRegistry micrometer = new SimpleMeterRegistry();
    private final BatchSpanProcessor spanBatch = BatchSpanProcessor.builder(new RecentSpanExporter())
            .setMaxQueueSize(1024)
            .setMaxExportBatchSize(128)
            .setScheduleDelay(Duration.ofMillis(500))
            .build();

    /** Returns the registry that the capture service's owner installs in the WildFly composite registry. */
    MeterRegistry micrometerRegistry() {
        return micrometer;
    }

    /** Samples the local Micrometer registry from the service's scheduled management task. */
    void sampleMicrometer() {
        long time = System.currentTimeMillis();
        for (Meter meter : micrometer.getMeters()) {
            Meter.Id id = meter.getId();
            String runtimeName = id.getTag(MICROMETER_DEPLOYMENT);
            String deployment = runtimeName == null ? id.getTag(DEPLOYMENT) : runtimeName;
            ModelNode attributes = new ModelNode().setEmptyObject();
            id.getTags().forEach(tag -> attributes.get(tag.getKey()).set(tag.getValue()));
            try {
                for (Measurement measurement : meter.measure()) {
                    Statistic statistic = measurement.getStatistic();
                    ModelNode sample = sample(id.getName(), MICROMETER, time, deployment, runtimeName != null, attributes);
                    sample.get("meter-type").set(id.getType().name());
                    String unit = switch (statistic) {
                        case COUNT, ACTIVE_TASKS -> null;
                        default -> {
                            if (meter instanceof Timer timer) {
                                yield timer.baseTimeUnit().name().toLowerCase(Locale.ROOT);
                            }
                            if (meter instanceof FunctionTimer timer) {
                                yield timer.baseTimeUnit().name().toLowerCase(Locale.ROOT);
                            }
                            if (meter instanceof LongTaskTimer timer) {
                                yield timer.baseTimeUnit().name().toLowerCase(Locale.ROOT);
                            }
                            yield id.getBaseUnit();
                        }
                    };
                    if (statistic == Statistic.COUNT) {
                        addMicrometerDistribution(sample, meter);
                    }
                    appendMetric(sample, unit, statistic.getTagValueRepresentation(), measurement.getValue());
                }
            } catch (RuntimeException e) {
                System.getLogger(CaptureService.class.getName()).log(System.Logger.Level.DEBUG, "Meter sampling failed", e);
            }
        }
    }

    /**
     * Reads recent samples for one already authorized scope, matching exact deployment identity before taking the limit.
     *
     * @param signal the signal requested from the capture store
     * @param deployment the authorized management deployment name, or null for server scope
     * @param runtimeName the runtime name of that deployment
     * @param source the requested metric source, or null for all sources
     * @param limit the maximum number of samples in the reply
     * @return a result containing newest captures first and the signal's capacity drop count
     */
    ModelNode read(String signal, String deployment, String runtimeName, String source, int limit) {
        RecentTelemetryStore store = switch (signal) {
            case "metrics" -> metrics;
            case "traces" -> traces;
            default -> throw new IllegalArgumentException("Unknown signal " + signal);
        };
        String serviceName = runtimeName == null ? null : Services.deploymentUnitName(runtimeName).getCanonicalName();
        String subdeploymentPrefix = runtimeName == null ? null
                : Services.JBOSS_DEPLOYMENT_SUB_UNIT.append(runtimeName).getCanonicalName() + ".";
        ModelNode result = new ModelNode().setEmptyObject();
        ModelNode samples = result.get("samples").setEmptyList();
        List<byte[]> snapshot = store.snapshot();
        int remaining = limit;
        for (int index = snapshot.size() - 1; index >= 0 && remaining > 0; index--) {
            ModelNode sample = ModelNode.fromJSONString(new String(snapshot.get(index), UTF_8));
            String sampleSource = sample.get("source").asString();
            if (source != null && !source.equals(sampleSource)) {
                continue;
            }
            String scope = sample.hasDefined(DEPLOYMENT) ? sample.get(DEPLOYMENT).asString() : null;
            if (!matchesScope(sample, sampleSource, scope, deployment, runtimeName, serviceName, subdeploymentPrefix)) {
                continue;
            }
            sample.remove(RUNTIME_SCOPE);
            if (deployment != null) {
                sample.get(DEPLOYMENT).set(deployment);
            }
            samples.add(sample);
            remaining--;
        }
        result.get("dropped").set(store.droppedEntries());
        return result;
    }

    /**
     * Matches the telemetry identity produced by each WildFly instrumentation path without using display attributes.
     *
     * @param sample the stored sample
     * @param source the telemetry producer
     * @param scope the stored deployment identifier
     * @param deployment the DMR deployment name selected by the operator
     * @param runtimeName the authorized deployment's runtime name
     * @param serviceName the canonical MSC service name for that deployment
     * @param subdeploymentPrefix the canonical MSC prefix reserved for subdeployments of that deployment
     * @return whether the sample belongs to the requested scope
     */
    private static boolean matchesScope(ModelNode sample, String source, String scope, String deployment, String runtimeName,
                                        String serviceName, String subdeploymentPrefix) {
        if (scope == null || deployment == null) {
            return scope == null && deployment == null;
        }
        if (OPENTELEMETRY.equals(source)) {
            return scope.equals(serviceName) || (subdeploymentPrefix != null && scope.startsWith(subdeploymentPrefix));
        }
        String expected = sample.hasDefined(RUNTIME_SCOPE) ? runtimeName : deployment;
        return Objects.equals(scope, expected);
    }

    /** {@inheritDoc} */
    @Override
    public CompletableResultCode export(Collection<MetricData> batch) {
        for (MetricData metric : batch) {
            switch (metric.getType()) {
                case LONG_GAUGE -> metric.getLongGaugeData().getPoints().forEach(point ->
                        appendPoint(metric, point, "value", point.getValue()));
                case DOUBLE_GAUGE -> metric.getDoubleGaugeData().getPoints().forEach(point ->
                        appendPoint(metric, point, "value", point.getValue()));
                case LONG_SUM -> metric.getLongSumData().getPoints().forEach(point ->
                        appendPoint(metric, point, metric.getLongSumData().isMonotonic() ? "sum" : "value", point.getValue()));
                case DOUBLE_SUM -> metric.getDoubleSumData().getPoints().forEach(point ->
                        appendPoint(metric, point, metric.getDoubleSumData().isMonotonic() ? "sum" : "value", point.getValue()));
                case HISTOGRAM -> metric.getHistogramData().getPoints().forEach(point -> {
                    ModelNode count = metricSample(metric, point);
                    addHistogramBuckets(count, metric.getUnit(), point);
                    appendMetric(count, null, "count", point.getCount());
                    appendPoint(metric, point, "sum", point.getSum());
                    if (point.hasMax()) {
                        appendPoint(metric, point, "max", point.getMax());
                    }
                });
                case EXPONENTIAL_HISTOGRAM -> metric.getExponentialHistogramData().getPoints().forEach(point -> {
                    ModelNode count = metricSample(metric, point);
                    addExponentialBuckets(count, metric.getUnit(), point);
                    appendMetric(count, null, "count", point.getCount());
                    appendPoint(metric, point, "sum", point.getSum());
                    if (point.hasMax()) {
                        appendPoint(metric, point, "max", point.getMax());
                    }
                });
                case SUMMARY -> metric.getSummaryData().getPoints().forEach(point -> {
                    ModelNode count = metricSample(metric, point);
                    point.getValues().forEach(quantile -> {
                        if (quantile.getQuantile() == 1) {
                            appendPoint(metric, point, "max", quantile.getValue());
                        } else {
                            addPercentile(count, metric.getUnit(), quantile.getQuantile(), quantile.getValue());
                        }
                    });
                    appendMetric(count, null, "count", point.getCount());
                    appendPoint(metric, point, "sum", point.getSum());
                });
            }
        }
        return CompletableResultCode.ofSuccess();
    }

    /**
     * Stores one numerical statistic for a metric point with the point's identity and timestamp.
     *
     * @param metric the metric descriptor and resource
     * @param point the measured dimensions and time
     * @param statistic the statistic name
     * @param value the recorded value
     */
    private void appendPoint(MetricData metric, PointData point, String statistic, double value) {
        appendMetric(metricSample(metric, point), "count".equals(statistic) ? null : metric.getUnit(), statistic, value);
    }

    /** Creates a sample with the SDK's scope, instrument semantics and aggregation interval. */
    private static ModelNode metricSample(MetricData metric, PointData point) {
        String deployment = metric.getResource().getAttribute(OTEL_DEPLOYMENT);
        ModelNode sample = sample(metric.getName(), OPENTELEMETRY, TimeUnit.NANOSECONDS.toMillis(point.getEpochNanos()),
                deployment, false, attributes(point.getAttributes()));
        String type = switch (metric.getType()) {
            case LONG_GAUGE, DOUBLE_GAUGE -> "GAUGE";
            case LONG_SUM -> metric.getLongSumData().isMonotonic() ? "COUNTER" : "GAUGE";
            case DOUBLE_SUM -> metric.getDoubleSumData().isMonotonic() ? "COUNTER" : "GAUGE";
            case HISTOGRAM, EXPONENTIAL_HISTOGRAM, SUMMARY -> "DISTRIBUTION_SUMMARY";
        };
        sample.get("meter-type").set(type);
        if (metric.getType() == MetricDataType.LONG_GAUGE || metric.getType() == MetricDataType.LONG_SUM) {
            sample.get("discrete").set(true);
        }
        AggregationTemporality temporality = switch (metric.getType()) {
            case LONG_GAUGE, DOUBLE_GAUGE -> null;
            case LONG_SUM -> metric.getLongSumData().getAggregationTemporality();
            case DOUBLE_SUM -> metric.getDoubleSumData().getAggregationTemporality();
            case HISTOGRAM -> metric.getHistogramData().getAggregationTemporality();
            case EXPONENTIAL_HISTOGRAM -> metric.getExponentialHistogramData().getAggregationTemporality();
            case SUMMARY -> AggregationTemporality.CUMULATIVE;
        };
        if (temporality != null) {
            sample.get("temporality").set(temporality.name());
            if (point.getStartEpochNanos() > 0) {
                sample.get("start-time").set(TimeUnit.NANOSECONDS.toMillis(point.getStartEpochNanos()));
            }
        }
        return sample;
    }

    /** Adds the SDK's disjoint explicit buckets, including the unbounded final bucket. */
    private static void addHistogramBuckets(ModelNode sample, String unit, HistogramPointData point) {
        List<Double> bounds = point.getBoundaries();
        List<Long> counts = point.getCounts();
        sample.get("bucket-unit").set(unit);
        ModelNode buckets = sample.get("buckets").setEmptyList();
        for (int index = 0; index < counts.size(); index++) {
            addBucket(buckets, Double.NEGATIVE_INFINITY,
                    index < bounds.size() ? bounds.get(index) : Double.POSITIVE_INFINITY, counts.get(index));
        }
    }

    /** Converts signed exponential buckets to numeric intervals without filling unreported ranges. */
    private static void addExponentialBuckets(ModelNode sample, String unit, ExponentialHistogramPointData point) {
        sample.get("bucket-unit").set(unit);
        ModelNode buckets = sample.get("buckets").setEmptyList();
        addExponentialSide(buckets, point.getNegativeBuckets(), true);
        if (point.getZeroCount() > 0) {
            addBucket(buckets, 0, 0, point.getZeroCount());
        }
        addExponentialSide(buckets, point.getPositiveBuckets(), false);
    }

    /** Writes one sign's buckets in ascending order so negative ranges precede zero. */
    private static void addExponentialSide(ModelNode buckets, ExponentialHistogramBuckets side, boolean negative) {
        List<Long> counts = side.getBucketCounts();
        double exponentStep = Math.scalb(1.0, -side.getScale());
        for (int index = 0; index < counts.size(); index++) {
            int bucketIndex = negative ? counts.size() - 1 - index : index;
            long count = counts.get(bucketIndex);
            if (count > 0) {
                long power = (long) side.getOffset() + bucketIndex;
                double lower = Math.pow(2, exponentStep * power);
                double upper = Math.pow(2, exponentStep * (power + 1));
                addBucket(buckets, negative ? -upper : lower, negative ? -lower : upper, count);
            }
        }
    }

    /** Stores the registry's reported bucket counts and percentiles from the same snapshot. */
    private static void addMicrometerDistribution(ModelNode sample, Meter meter) {
        HistogramSnapshot snapshot;
        TimeUnit timeUnit = null;
        if (meter instanceof Timer timed) {
            snapshot = timed.takeSnapshot();
            timeUnit = timed.baseTimeUnit();
        } else if (meter instanceof DistributionSummary summary) {
            snapshot = summary.takeSnapshot();
        } else {
            return;
        }
        String unit = timeUnit == null ? Objects.toString(meter.getId().getBaseUnit(), "")
                : timeUnit.name().toLowerCase(Locale.ROOT);
        for (ValueAtPercentile percentile : snapshot.percentileValues()) {
            addPercentile(sample, unit, percentile.percentile(), timeUnit == null ? percentile.value() : percentile.value(timeUnit));
        }
        CountAtBucket[] counts = snapshot.histogramCounts();
        if (counts.length == 0) {
            return;
        }
        sample.get("bucket-unit").set(timeUnit == null ? unit : "ms");
        ModelNode buckets = sample.get("buckets").setEmptyList();
        long previous = 0;
        for (CountAtBucket bucket : counts) {
            long count = (long) bucket.count();
            double bound = timeUnit == null ? bucket.bucket() : bucket.bucket(TimeUnit.MILLISECONDS);
            addBucket(buckets, Double.NEGATIVE_INFINITY, bound, count - previous);
            previous = count;
        }
    }

    /** Stores a finite reported percentile alongside the corresponding count sample. */
    private static void addPercentile(ModelNode sample, String unit, double rank, double value) {
        if (Double.isFinite(rank) && Double.isFinite(value)) {
            ModelNode percentile = new ModelNode().setEmptyObject();
            percentile.get("rank").set(rank);
            percentile.get("value").set(value);
            sample.get("percentile-unit").set(unit);
            sample.get("percentiles").add(percentile);
        }
    }

    /** Stores a bucket count with any explicit, finite boundaries. */
    private static void addBucket(ModelNode buckets, double lower, double upper, long count) {
        ModelNode bucket = new ModelNode().setEmptyObject();
        bucket.get("count").set(count);
        if (Double.isFinite(lower)) {
            bucket.get("lower-bound").set(lower);
        }
        if (Double.isFinite(upper)) {
            bucket.get("upper-bound").set(upper);
        }
        buckets.add(bucket);
    }

    /**
     * Stores one finite numeric sample in the bounded metric history.
     *
     * @param sample the metric identity and scope
     * @param unit the metric unit if available
     * @param statistic the statistic reported
     * @param value the recorded value
     */
    private void appendMetric(ModelNode sample, String unit, String statistic, double value) {
        if (Double.isFinite(value)) {
            sample.get("statistic").set(statistic);
            sample.get("value").set(value);
            if (unit != null && !unit.isEmpty()) {
                sample.get("unit").set(unit);
            }
            metrics.append(sample.toJSONString(true).getBytes(UTF_8));
        }
    }

    /**
     * Creates the fields shared by the two types of telemetry.
     *
     * @param name the instrument or span name
     * @param source the producer
     * @param timestamp the time in epoch milliseconds
     * @param deployment the producer's deployment identity
     * @param runtimeScope whether the Micrometer identity uses the runtime name
     * @param attributes the dimensions exposed by the telemetry producer
     * @return the new sample
     */
    private static ModelNode sample(String name, String source, long timestamp, String deployment, boolean runtimeScope,
                                    ModelNode attributes) {
        ModelNode sample = new ModelNode().setEmptyObject();
        sample.get("name").set(name);
        sample.get("source").set(source);
        sample.get("timestamp").set(timestamp);
        sample.get("attributes").set(attributes);
        if (deployment != null && !deployment.isEmpty()) {
            sample.get(DEPLOYMENT).set(deployment);
            if (runtimeScope) {
                sample.get(RUNTIME_SCOPE).set(true);
            }
        }
        return sample;
    }

    /**
     * Serializes SDK attributes as display dimensions, including list-valued attributes.
     *
     * @param values the SDK attributes
     * @return the display attributes
     */
    private static ModelNode attributes(Attributes values) {
        ModelNode attributes = new ModelNode().setEmptyObject();
        values.forEach((key, value) -> attributes.get(key.getKey()).set(value.toString()));
        return attributes;
    }

    /** {@inheritDoc} */
    @Override
    public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
        return AggregationTemporality.CUMULATIVE;
    }

    /** {@inheritDoc} */
    @Override
    public boolean isStartRequired() {
        return false;
    }

    /** {@inheritDoc} */
    @Override
    public void onStart(Context context, ReadWriteSpan span) {
    }

    /** {@inheritDoc} */
    @Override
    public boolean isEndRequired() {
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public void onEnd(ReadableSpan span) {
        spanBatch.onEnd(span);
    }

    /** {@inheritDoc} */
    @Override
    public CompletableResultCode forceFlush() {
        return spanBatch.forceFlush();
    }

    /** {@inheritDoc} */
    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    /** Leaves capture available when an individual SDK shuts down. */
    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }

    /** Releases the resources owned by the capture service. */
    @Override
    public void close() {
        stop();
    }

    /** Stops the worker and registry when the management service itself stops. */
    void stop() {
        spanBatch.shutdown().join(5, TimeUnit.SECONDS);
        micrometer.close();
    }

    /** Serializes completed spans on the SDK batch worker, away from the application thread. */
    private final class RecentSpanExporter implements SpanExporter {
        /** {@inheritDoc} */
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            for (SpanData span : spans) {
                long start = span.getStartEpochNanos();
                ModelNode sample = sample(span.getName(), OPENTELEMETRY, TimeUnit.NANOSECONDS.toMillis(start),
                        span.getResource().getAttribute(OTEL_DEPLOYMENT), false, attributes(span.getAttributes()));
                sample.get("trace-id").set(span.getTraceId());
                sample.get("span-id").set(span.getSpanId());
                if (span.getParentSpanContext().isValid()) {
                    sample.get("parent-span-id").set(span.getParentSpanId());
                }
                sample.get("duration").set((span.getEndEpochNanos() - start) / 1_000_000.0);
                sample.get("status").set(span.getStatus().getStatusCode().name());
                traces.append(sample.toJSONString(true).getBytes(UTF_8));
            }
            return CompletableResultCode.ofSuccess();
        }

        /** {@inheritDoc} */
        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        /** {@inheritDoc} */
        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
