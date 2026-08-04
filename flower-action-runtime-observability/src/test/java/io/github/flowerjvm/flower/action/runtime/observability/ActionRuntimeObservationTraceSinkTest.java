package io.github.flowerjvm.flower.action.runtime.observability;

import io.github.flowerjvm.flower.action.runtime.audit.AuditEvent;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEventType;
import io.github.flowerjvm.flower.observability.tracing.FlowerObservationEvent;
import io.github.flowerjvm.flower.observability.tracing.InMemoryFlowerObservationSink;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ActionRuntimeObservationTraceSinkTest {

    private static final Instant NOW = Instant.parse("2026-08-04T02:03:04Z");

    @Test
    void mapsSafeAuditMetadataAndExcludesSensitivePayloads() {
        InMemoryFlowerObservationSink sink = new InMemoryFlowerObservationSink();
        ActionRuntimeObservationTraceSink adapter = new ActionRuntimeObservationTraceSink(
                sink,
                event -> new ActionRuntimeObservationCorrelation(
                        "agent-trace-9", "action-run-2", "agent-run-2"));
        AuditEvent audit = event(
                "event-1",
                AuditEventType.ACTION_EXECUTION_COMPLETED,
                Map.of(
                        "status", "SUCCEEDED",
                        "code", "OK",
                        "message", "secret execution message",
                        "output", Map.of("apiKey", "secret-key"),
                        "metadata", Map.of("token", "secret-token"),
                        "proposerId", "secret-user"));

        adapter.record(audit);

        FlowerObservationEvent observed = sink.snapshot().get(0);
        assertThat(observed.source()).isEqualTo(ActionRuntimeObservationTraceSink.SOURCE);
        assertThat(observed.eventId()).isEqualTo("event-1");
        assertThat(observed.eventType()).isEqualTo("ACTION_EXECUTION_COMPLETED");
        assertThat(observed.traceId()).isEqualTo("agent-trace-9");
        assertThat(observed.runId()).isEqualTo("action-run-2");
        assertThat(observed.parentRunId()).isEqualTo("agent-run-2");
        assertThat(observed.operationId()).isEqualTo("proposal-7");
        assertThat(observed.operationName()).isEqualTo("game.server.restart");
        assertThat(observed.occurredAt()).isEqualTo(NOW);
        assertThat(observed.attributes())
                .containsEntry("action.proposal.id", "proposal-7")
                .containsEntry("action.id", "game.server.restart")
                .containsEntry("action.payload.status", "SUCCEEDED")
                .containsEntry("action.payload.code", "OK");
        assertThat(observed.attributes().toString())
                .doesNotContain("secret execution message")
                .doesNotContain("secret-key")
                .doesNotContain("secret-token")
                .doesNotContain("secret-user")
                .doesNotContain("secret-tenant");
        assertThat(adapter.publishedCount()).isEqualTo(1L);
        assertThat(adapter.failureCount()).isZero();
    }

    @Test
    void nativeCorrelationFallsBackAndTerminalEventsClearLocalSequence() {
        InMemoryFlowerObservationSink sink = new InMemoryFlowerObservationSink();
        ActionRuntimeObservationTraceSink adapter = new ActionRuntimeObservationTraceSink(sink);

        adapter.record(event("event-1", AuditEventType.ACTION_PROPOSED, Map.of()));
        adapter.record(event("event-2", AuditEventType.ACTION_DENIED, Map.of("reason", "secret")));
        adapter.record(event("event-3", AuditEventType.ACTION_PROPOSED, Map.of()));

        List<FlowerObservationEvent> events = sink.snapshot();
        assertThat(events).extracting(FlowerObservationEvent::traceId)
                .containsOnly("trace-1");
        assertThat(events).extracting(FlowerObservationEvent::runId)
                .containsOnly("run-1");
        assertThat(events).extracting(FlowerObservationEvent::sequence)
                .containsExactly(1L, 2L, 1L);
        assertThat(events.get(1).attributes().toString()).doesNotContain("secret");
    }

    @Test
    void observationFailureCannotChangeActionRuntimeBehavior() {
        ActionRuntimeObservationTraceSink adapter = new ActionRuntimeObservationTraceSink(
                ignored -> {
                    throw new IllegalStateException("storage unavailable");
                });

        adapter.record(event("event-1", AuditEventType.ACTION_PROPOSED, Map.of()));

        assertThat(adapter.publishedCount()).isZero();
        assertThat(adapter.failureCount()).isEqualTo(1L);
    }

    private static AuditEvent event(
            String eventId,
            AuditEventType type,
            Map<String, Object> payload) {
        return new AuditEvent(
                eventId,
                type,
                "proposal-7",
                "game.server.restart",
                "run-1",
                "trace-1",
                "secret-tenant",
                "secret-user",
                NOW,
                payload);
    }
}
