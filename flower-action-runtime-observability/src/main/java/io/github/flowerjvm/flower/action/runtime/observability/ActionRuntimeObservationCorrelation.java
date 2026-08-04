package io.github.flowerjvm.flower.action.runtime.observability;

/** Correlation selected for one Action Runtime audit event. */
public record ActionRuntimeObservationCorrelation(
        String traceId,
        String runId,
        String parentRunId) {

    public ActionRuntimeObservationCorrelation {
        traceId = requireText("traceId", traceId);
        runId = requireText("runId", runId);
        parentRunId = clean(parentRunId);
    }

    private static String requireText(String name, String value) {
        String selected = clean(value);
        if (selected == null) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return selected;
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String selected = value.trim();
        return selected.isEmpty() ? null : selected;
    }
}
