package io.github.flowerjvm.flower.action.runtime.observability;

import io.github.flowerjvm.flower.action.runtime.audit.AuditEvent;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEventType;
import io.github.flowerjvm.flower.action.runtime.audit.TraceSink;
import io.github.flowerjvm.flower.observability.tracing.FlowerObservationEvent;
import io.github.flowerjvm.flower.observability.tracing.FlowerObservationSink;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Maps Action Runtime audit events to common Flower observation events.
 * The default payload allowlist excludes reasons, messages, metadata, outputs,
 * principals, and user identifiers.
 */
public final class ActionRuntimeObservationTraceSink implements TraceSink {

    public static final String SOURCE = "flower-action-runtime";

    private static final Set<String> DEFAULT_PAYLOAD_ATTRIBUTES = Set.of(
            "requestChannel",
            "proposerType",
            "riskLevel",
            "effect",
            "valid",
            "type",
            "previousType",
            "currentType",
            "allowed",
            "code",
            "status",
            "approvalId",
            "decision",
            "operationId",
            "dueAt");

    private static final Set<AuditEventType> TERMINAL_TYPES = Set.of(
            AuditEventType.APPROVAL_REJECTED,
            AuditEventType.APPROVAL_EXPIRED,
            AuditEventType.ACTION_EXECUTION_COMPLETED,
            AuditEventType.ACTION_EXECUTION_FAILED,
            AuditEventType.ACTION_EXECUTION_CANCELLED,
            AuditEventType.ACTION_RUNTIME_FAILED,
            AuditEventType.ACTION_DENIED,
            AuditEventType.ACTION_DUPLICATE);

    private final FlowerObservationSink destination;
    private final ActionRuntimeObservationCorrelationResolver correlationResolver;
    private final Set<String> payloadAttributeAllowlist;
    private final String segmentId = UUID.randomUUID().toString();
    private final ConcurrentMap<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public ActionRuntimeObservationTraceSink(FlowerObservationSink destination) {
        this(
                destination,
                ActionRuntimeObservationCorrelationResolver.nativeCorrelation(),
                DEFAULT_PAYLOAD_ATTRIBUTES);
    }

    public ActionRuntimeObservationTraceSink(
            FlowerObservationSink destination,
            ActionRuntimeObservationCorrelationResolver correlationResolver) {
        this(destination, correlationResolver, DEFAULT_PAYLOAD_ATTRIBUTES);
    }

    public ActionRuntimeObservationTraceSink(
            FlowerObservationSink destination,
            ActionRuntimeObservationCorrelationResolver correlationResolver,
            Set<String> payloadAttributeAllowlist) {
        if (destination == null) {
            throw new IllegalArgumentException("destination must not be null");
        }
        if (correlationResolver == null) {
            throw new IllegalArgumentException("correlationResolver must not be null");
        }
        this.destination = destination;
        this.correlationResolver = correlationResolver;
        this.payloadAttributeAllowlist = copyAllowlist(payloadAttributeAllowlist);
    }

    @Override
    public void record(AuditEvent event) {
        String terminalRunId = null;
        try {
            if (event == null) {
                throw new IllegalArgumentException("event must not be null");
            }
            ActionRuntimeObservationCorrelation correlation = correlationResolver.resolve(event);
            if (correlation == null) {
                throw new IllegalStateException("correlationResolver returned null");
            }
            terminalRunId = correlation.runId();
            long sequence = sequences.computeIfAbsent(
                    correlation.runId(), ignored -> new AtomicLong()).incrementAndGet();
            Map<String, Object> attributes = attributes(event);
            attributes.put("flower.observation.segment.id", segmentId);
            destination.publish(FlowerObservationEvent.builder(SOURCE, event.type().name())
                    .eventId(event.eventId())
                    .traceId(correlation.traceId())
                    .runId(correlation.runId())
                    .parentRunId(correlation.parentRunId())
                    .operationId(textOrNull(event.proposalId()))
                    .operationName(textOrNull(event.actionId()))
                    .sequence(sequence)
                    .occurredAt(event.occurredAt())
                    .attributes(attributes)
                    .build());
            published.incrementAndGet();
        } catch (RuntimeException failure) {
            failures.incrementAndGet();
        } finally {
            if (terminalRunId != null
                    && event != null
                    && TERMINAL_TYPES.contains(event.type())) {
                sequences.remove(terminalRunId);
            }
        }
    }

    public Set<String> payloadAttributeAllowlist() {
        return payloadAttributeAllowlist;
    }

    public long publishedCount() {
        return published.get();
    }

    public long failureCount() {
        return failures.get();
    }

    private Map<String, Object> attributes(AuditEvent event) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        putText(attributes, "action.proposal.id", event.proposalId());
        putText(attributes, "action.id", event.actionId());
        for (Map.Entry<String, Object> entry : event.payload().entrySet()) {
            if (payloadAttributeAllowlist.contains(entry.getKey()) && entry.getValue() != null) {
                attributes.put("action.payload." + entry.getKey(), entry.getValue());
            }
        }
        return attributes;
    }

    private static Set<String> copyAllowlist(Set<String> allowlist) {
        if (allowlist == null) {
            throw new IllegalArgumentException("payloadAttributeAllowlist must not be null");
        }
        Set<String> copy = new LinkedHashSet<>();
        for (String name : allowlist) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("payload attribute name must not be blank");
            }
            copy.add(name.trim());
        }
        return Collections.unmodifiableSet(copy);
    }

    private static void putText(Map<String, Object> attributes, String name, String value) {
        String selected = textOrNull(value);
        if (selected != null) {
            attributes.put(name, selected);
        }
    }

    private static String textOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
