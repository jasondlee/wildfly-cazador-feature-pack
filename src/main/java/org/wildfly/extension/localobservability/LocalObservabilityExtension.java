/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.localobservability;

import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.DEPLOYMENT;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.OPERATION_HEADERS;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.READ_RESOURCE_OPERATION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.RUNTIME_NAME;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUBSYSTEM;

import java.util.EnumSet;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.jboss.as.controller.Extension;
import org.jboss.as.controller.ExtensionContext;
import org.jboss.as.controller.ModelVersion;
import org.jboss.as.controller.OperationContext;
import org.jboss.as.controller.OperationFailedException;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.PersistentResourceXMLDescription;
import org.jboss.as.controller.PersistentResourceXMLDescriptionReader;
import org.jboss.as.controller.PersistentResourceXMLDescriptionWriter;
import org.jboss.as.controller.ResourceDefinition;
import org.jboss.as.controller.ResourceRegistration;
import org.jboss.as.controller.SimpleAttributeDefinition;
import org.jboss.as.controller.SimpleAttributeDefinitionBuilder;
import org.jboss.as.controller.SimpleOperationDefinitionBuilder;
import org.jboss.as.controller.SubsystemRegistration;
import org.jboss.as.controller.access.Action.ActionEffect;
import org.jboss.as.controller.access.constraint.SensitivityClassification;
import org.jboss.as.controller.access.management.SensitiveTargetAccessConstraintDefinition;
import org.jboss.as.controller.capability.RuntimeCapability;
import org.jboss.as.controller.descriptions.SubsystemResourceDescriptionResolver;
import org.jboss.as.controller.operations.common.Util;
import org.jboss.as.controller.operations.validation.IntRangeValidator;
import org.jboss.as.controller.operations.validation.StringAllowedValuesValidator;
import org.jboss.as.controller.parsing.ExtensionParsingContext;
import org.jboss.as.controller.registry.ManagementResourceRegistration;
import org.jboss.as.controller.registry.OperationEntry;
import org.jboss.as.server.ServerService;
import org.jboss.dmr.ModelNode;
import org.jboss.dmr.ModelType;
import org.jboss.msc.service.ServiceName;
import org.wildfly.service.BlockingLifecycle;
import org.wildfly.service.Installer.StartWhen;
import org.wildfly.service.descriptor.NullaryServiceDescriptor;
import org.wildfly.subsystem.resource.ManagementResourceRegistrar;
import org.wildfly.subsystem.resource.ResourceDescriptor;
import org.wildfly.subsystem.resource.operation.ResourceOperationRuntimeHandler;
import org.wildfly.subsystem.service.ResourceServiceInstaller;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

/** Installs the opt-in capture service and exposes scoped telemetry through WildFly management. */
public final class LocalObservabilityExtension implements Extension {
    private static final String NAME = "local-observability";
    private static final String NAMESPACE = "urn:wildfly:local-observability:1.0";
    private static final PathElement PATH = PathElement.pathElement(SUBSYSTEM, NAME);
    private static final PathElement MICROMETER = PathElement.pathElement(SUBSYSTEM, "micrometer");
    private static final SubsystemResourceDescriptionResolver RESOLVER =
            new SubsystemResourceDescriptionResolver(NAME, LocalObservabilityExtension.class);
    private static final PersistentResourceXMLDescription XML = PersistentResourceXMLDescription.builder(PATH, NAMESPACE).build();
    private static final NullaryServiceDescriptor<CaptureService> CAPTURE_SERVICE =
            NullaryServiceDescriptor.of("org.wildfly.extension.local-observability", CaptureService.class);
    private static final NullaryServiceDescriptor<SpanProcessor> SPAN_SERVICE =
            NullaryServiceDescriptor.of("org.wildfly.extension.opentelemetry.local-span-processor", SpanProcessor.class);
    private static final NullaryServiceDescriptor<MetricExporter> METRIC_SERVICE =
            NullaryServiceDescriptor.of("org.wildfly.extension.opentelemetry.local-metric-exporter", MetricExporter.class);
    private static final NullaryServiceDescriptor<CompositeMeterRegistry> MICROMETER_REGISTRY =
            NullaryServiceDescriptor.of("org.wildfly.extension.micrometer.registry", CompositeMeterRegistry.class);
    private static final RuntimeCapability<Void> CAPTURE_CAPABILITY = RuntimeCapability.Builder.of(CAPTURE_SERVICE).build();
    private static final RuntimeCapability<Void> SPAN_CAPABILITY = RuntimeCapability.Builder.of(SPAN_SERVICE).build();
    private static final RuntimeCapability<Void> METRIC_CAPABILITY = RuntimeCapability.Builder.of(METRIC_SERVICE).build();

    private static final SimpleAttributeDefinition SIGNAL = SimpleAttributeDefinitionBuilder
            .create("signal", ModelType.STRING)
            .setValidator(new StringAllowedValuesValidator("metrics", "traces"))
            .build();
    private static final SimpleAttributeDefinition SCOPE = SimpleAttributeDefinitionBuilder
            .create(DEPLOYMENT, ModelType.STRING, true).build();
    private static final SimpleAttributeDefinition SOURCE = SimpleAttributeDefinitionBuilder
            .create("source", ModelType.STRING, true)
            .setValidator(new StringAllowedValuesValidator("opentelemetry", "micrometer"))
            .build();
    private static final SimpleAttributeDefinition LIMIT = SimpleAttributeDefinitionBuilder
            .create("limit", ModelType.INT, true)
            .setDefaultValue(new ModelNode(500))
            .setValidator(new IntRangeValidator(1, CaptureService.MAX_ENTRIES, true, false))
            .build();

    /** {@inheritDoc} */
    @Override
    public void initialize(ExtensionContext context) {
        SubsystemRegistration subsystem = context.registerSubsystem(NAME, ModelVersion.create(1, 0));
        subsystem.registerXMLElementWriter(new PersistentResourceXMLDescriptionWriter(XML));
        ManagementResourceRegistration registry = subsystem.registerSubsystemModel(
                ResourceDefinition.builder(ResourceRegistration.of(PATH), RESOLVER).build());
        AtomicReference<CaptureService> capture = new AtomicReference<>();
        ManagementResourceRegistrar.of(ResourceDescriptor.builder(RESOLVER)
                .addCapability(CAPTURE_CAPABILITY)
                .addCapability(SPAN_CAPABILITY)
                .addCapability(METRIC_CAPABILITY)
                .withAddOperationRestartFlag(OperationEntry.Flag.RESTART_ALL_SERVICES)
                .withRemoveOperationRestartFlag(OperationEntry.Flag.RESTART_ALL_SERVICES)
                .withRuntimeHandler(ResourceOperationRuntimeHandler.configureService(
                        (operation, model) -> configure(operation, capture)))
                .build()).register(registry);
        registry.registerOperationHandler(new SimpleOperationDefinitionBuilder("read-telemetry", RESOLVER)
                .setParameters(SIGNAL, SCOPE, SOURCE, LIMIT)
                .setReplyType(ModelType.OBJECT)
                .setReadOnly()
                .setRuntimeOnly()
                .setAccessConstraints(new SensitiveTargetAccessConstraintDefinition(
                        new SensitivityClassification(NAME, "telemetry", false, true, true)))
                .build(), (operation, request) -> readTelemetry(operation, request, capture));
    }

    /** {@inheritDoc} */
    @Override
    public void initializeParsers(ExtensionParsingContext context) {
        context.setSubsystemXmlMapping(NAME, NAMESPACE, new PersistentResourceXMLDescriptionReader(XML));
    }

    /**
     * Provides capture to OpenTelemetry and attaches a Micrometer registry when the subsystem is in the model.
     *
     * @param context the current management operation
     * @param capture the holder populated while the capture service is running
     * @return the installer for the single shared capture service
     */
    private static ResourceServiceInstaller configure(OperationContext context, AtomicReference<CaptureService> capture) {
        boolean micrometerPresent = context.readResourceFromRoot(PathAddress.EMPTY_ADDRESS, false).hasChild(MICROMETER);
        ServiceDependency<CompositeMeterRegistry> registry = micrometerPresent
                ? ServiceDependency.on(MICROMETER_REGISTRY) : ServiceDependency.of(null);
        ServiceDependency<ScheduledExecutorService> scheduler = micrometerPresent
                ? ServiceDependency.on(ServerService.JBOSS_SERVER_SCHEDULED_EXECUTOR) : ServiceDependency.of(null);
        return ServiceInstaller.BlockingBuilder.of(CaptureService::new)
                .provides(CAPTURE_SERVICE)
                .provides(ServiceName.parse(SPAN_SERVICE.getName()))
                .provides(ServiceName.parse(METRIC_SERVICE.getName()))
                .requires(registry)
                .requires(scheduler)
                .withLifecycle(service -> captureLifecycle(service, registry.get(), scheduler.get()))
                .withCaptor(capture::set)
                .startWhen(StartWhen.INSTALLED)
                .build();
    }

    /**
     * Attaches the local registry for the lifetime of capture and cancels sampling before removing it.
     *
     * @param capture the capture sink
     * @param registry the optional Micrometer composite
     * @param scheduler the server scheduler
     * @return the lifecycle of the capture sink and its optional sampling task
     */
    private static BlockingLifecycle captureLifecycle(CaptureService capture, CompositeMeterRegistry registry,
                                                       ScheduledExecutorService scheduler) {
        if (registry == null) {
            return BlockingLifecycle.<CaptureService>compose(CaptureService::stop).apply(capture);
        }
        AtomicReference<ScheduledFuture<?>> sampling = new AtomicReference<>();
        return BlockingLifecycle.<CaptureService>compose(service -> {
            registry.add(service.micrometerRegistry());
            sampling.set(scheduler.scheduleWithFixedDelay(service::sampleMicrometer, 5, 5, TimeUnit.SECONDS));
        }, service -> {
            ScheduledFuture<?> task = sampling.getAndSet(null);
            if (task != null) {
                task.cancel(false);
            }
            registry.remove(service.micrometerRegistry());
        }, CaptureService::stop).apply(capture);
    }

    /**
     * Resolves the deployment's canonical runtime identity only after authorizing the requested scope.
     *
     * @param context the current management operation
     * @param operation the read request
     * @param activeCapture the currently running capture service
     * @throws OperationFailedException if the scope or parameters are invalid
     */
    private static void readTelemetry(OperationContext context, ModelNode operation,
                                      AtomicReference<CaptureService> activeCapture) throws OperationFailedException {
        context.authorizeOperation(operation.clone()).failIfDenied(operation);
        String signal = SIGNAL.resolveModelAttribute(context, operation).asString();
        String deployment = SCOPE.resolveModelAttribute(context, operation).asStringOrNull();
        String source = SOURCE.resolveModelAttribute(context, operation).asStringOrNull();
        int limit = LIMIT.resolveModelAttribute(context, operation).asInt();
        String runtimeName = null;
        if (deployment != null) {
            PathAddress address = PathAddress.pathAddress(PathElement.pathElement(DEPLOYMENT, deployment));
            if (address.isMultiTarget()) {
                throw new OperationFailedException("Select a single deployment");
            }
            ModelNode readDeployment = Util.createEmptyOperation(READ_RESOURCE_OPERATION, address);
            if (operation.hasDefined(OPERATION_HEADERS)) {
                readDeployment.get(OPERATION_HEADERS).set(operation.get(OPERATION_HEADERS));
            }
            context.authorize(readDeployment, EnumSet.of(ActionEffect.ADDRESS, ActionEffect.READ_CONFIG, ActionEffect.READ_RUNTIME))
                    .failIfDenied(readDeployment);
            runtimeName = context.readResourceFromRoot(address, false).getModel().get(RUNTIME_NAME).asString();
        }
        String scopeRuntimeName = runtimeName;
        context.addStep((runtime, ignored) -> {
            CaptureService capture = activeCapture.get();
            if (capture == null) {
                throw new OperationFailedException("Local telemetry capture is unavailable");
            }
            runtime.getResult().set(capture.read(signal, deployment, scopeRuntimeName, source, limit));
        }, OperationContext.Stage.RUNTIME);
    }
}
