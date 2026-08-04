package io.github.flowerjvm.flower.action.runtime.observability;

import io.github.flowerjvm.flower.action.runtime.audit.AuditEvent;

/** Resolves host or parent-agent correlation for an Action Runtime event. */
@FunctionalInterface
public interface ActionRuntimeObservationCorrelationResolver {

    ActionRuntimeObservationCorrelation resolve(AuditEvent event);

    static ActionRuntimeObservationCorrelationResolver nativeCorrelation() {
        return event -> {
            String runId = firstText(event.runId(), event.proposalId(), event.eventId());
            String traceId = firstText(event.traceId(), runId);
            return new ActionRuntimeObservationCorrelation(traceId, runId, null);
        };
    }

    private static String firstText(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        throw new IllegalArgumentException("at least one correlation identifier is required");
    }
}
