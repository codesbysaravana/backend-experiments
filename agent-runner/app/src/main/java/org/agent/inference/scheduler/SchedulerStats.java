package org.agent.inference.scheduler;

public record SchedulerStats(
        long completedRequests,
        long totalGeneratedTokens,
        long paddedTokenSlots,
        int peakActiveSequences,
        long peakKvTokens,
        long kvBudgetTokens,
        long admissionDeferrals,
        long preemptions,
        long recomputedTokens) {

    public SchedulerStats {
        if (completedRequests < 0 || totalGeneratedTokens < 0 || paddedTokenSlots < 0
                || peakActiveSequences < 0 || peakKvTokens < 0 || kvBudgetTokens < 1
                || admissionDeferrals < 0 || preemptions < 0 || recomputedTokens < 0) {
            throw new IllegalArgumentException("Stats counters must be valid non-negative numbers");
        }
    }

    public double paddingWasteRatio() {
        long totalSlots = totalGeneratedTokens + paddedTokenSlots;
        if (totalSlots == 0) {
            return 0.0;
        }
        return (double) paddedTokenSlots / totalSlots;
    }

    public double peakKvUtilization() {
        return (double) peakKvTokens / kvBudgetTokens;
    }
}
