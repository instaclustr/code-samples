package local.newsdemo;

/**
 * Internal wrapper forwarded by {@link BreakingNewsProcessor} so the topology can split
 * breaking alerts to {@code news-breaking} and decision traces to {@code news-detector-trace}.
 */
public record DetectorOutput(
    BreakingNewsAlert alert,
    DetectorDecision decision
) {
    public static DetectorOutput ofAlert(BreakingNewsAlert alert) {
        return new DetectorOutput(alert, null);
    }

    public static DetectorOutput ofDecision(DetectorDecision decision) {
        return new DetectorOutput(null, decision);
    }
}
