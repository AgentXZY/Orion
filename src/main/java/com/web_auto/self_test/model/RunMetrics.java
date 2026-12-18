package com.web_auto.self_test.model;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Wall-clock latency telemetry for one automation run (System.nanoTime based).
 * Collects the initial planner time, a per-step breakdown by {@link Stage},
 * the first-to-last LLM call span, the final verification step and the total.
 * Not thread-safe: one instance per run, used from the run's thread.
 */
public class RunMetrics {

    /** Timed stages of a step, in display order. */
    public enum Stage {
        DOM("DOM"),
        VISION("Vision"),
        EMBEDDING("Embed"),
        EXECUTOR_LLM("LLM"),
        ACTION("Act"),
        REPLAN("Replan"),
        PREFLIGHT("Verify");

        private final String label;

        Stage(String label) { this.label = label; }

        public String label() { return label; }
    }

    /** Timing of one loop step. A stage missing from the map did not run in that step. */
    public static class StepMetrics {
        private final int step;
        private final long startNs;
        private final Map<Stage, Long> stageNs = new EnumMap<>(Stage.class);
        private long totalNs = -1;
        private boolean finalVerification;
        private boolean embeddingCached;
        private String embeddingSkipReason; // non-null: list too small to need ranking

        StepMetrics(int step, long startNs) {
            this.step = step;
            this.startNs = startNs;
        }

        /** Adds elapsed time to a stage (accumulates if the stage runs more than once). */
        public void add(Stage stage, long nanos) {
            stageNs.merge(stage, Math.max(0, nanos), Long::sum);
        }

        /** Adds the time elapsed since {@code startNanos} to a stage. */
        public void addSince(Stage stage, long startNanos) {
            add(stage, System.nanoTime() - startNanos);
        }

        public void markFinalVerification() { finalVerification = true; }

        /** The ranked element list was reused from the cache: no embedding call this step. */
        public void markEmbeddingCached() { embeddingCached = true; }

        public boolean isEmbeddingCached() { return embeddingCached; }

        /** No embedding call: the list already fits the prompt budget (e.g. reason "<=50"). */
        public void markEmbeddingSkipped(String reason) { embeddingSkipReason = reason; }

        public boolean isEmbeddingSkipped() { return embeddingSkipReason != null; }

        public boolean isFinalVerification() { return finalVerification; }

        public int getStep() { return step; }

        /** Stage time in ms, or -1 if the stage did not run. */
        public long getStageMs(Stage stage) {
            Long ns = stageNs.get(stage);
            return ns == null ? -1 : toMs(ns);
        }

        /** Step wall-clock time in ms, or -1 while the step is still open. */
        public long getTotalMs() { return totalNs < 0 ? -1 : toMs(totalNs); }

        void close(long endNs) {
            if (totalNs < 0) totalNs = Math.max(0, endNs - startNs);
        }

        /** e.g. "⏱️ Step 2: 2410ms [DOM: 35ms | Vision: 1620ms | Embed: 180ms | LLM: 490ms | Act: 85ms]" */
        public String formatLine() {
            List<String> parts = new ArrayList<>();
            for (Stage s : Stage.values()) {
                long ms = getStageMs(s);
                // only shown when they happened
                if ((s == Stage.REPLAN || s == Stage.PREFLIGHT) && ms < 0) continue;
                if (s == Stage.EMBEDDING && ms < 0 && embeddingSkipReason != null) {
                    parts.add(s.label() + ": skipped (" + embeddingSkipReason + ")");
                    continue;
                }
                if (s == Stage.EMBEDDING && ms < 0 && embeddingCached) {
                    parts.add(s.label() + ": cached");
                    continue;
                }
                parts.add(s.label() + ": " + (ms < 0 ? "skipped" : ms + "ms"));
            }
            return "⏱️ Step " + step + ": " + getTotalMs() + "ms [" + String.join(" | ", parts) + "]"
                + (finalVerification ? " (final verification)" : "");
        }
    }

    private final long runStartNs;
    private long runEndNs = -1;
    private long plannerNs = -1;
    private long firstLlmStartNs = -1;
    private long lastLlmEndNs = -1;
    private int llmCalls;
    private final List<StepMetrics> steps = new ArrayList<>();
    private StepMetrics openStep;

    public RunMetrics() {
        this(System.nanoTime());
    }

    RunMetrics(long runStartNs) {
        this.runStartNs = runStartNs;
    }

    /** Initial (bootstrap) planner call. Also counted as an LLM call. */
    public void recordPlanner(long startNs, long endNs) {
        plannerNs = Math.max(0, endNs - startNs);
        recordLlmCall(startNs, endNs);
    }

    /** Any LLM call (planner, replanner, executor): feeds the first-to-last LLM span. */
    public void recordLlmCall(long startNs, long endNs) {
        if (firstLlmStartNs < 0 || startNs < firstLlmStartNs) firstLlmStartNs = startNs;
        if (endNs > lastLlmEndNs) lastLlmEndNs = endNs;
        llmCalls++;
    }

    /** Opens a new step (closes any open one first). */
    public StepMetrics startStep(int step) {
        return startStep(step, System.nanoTime());
    }

    StepMetrics startStep(int step, long nowNs) {
        endStep(nowNs);
        openStep = new StepMetrics(step, nowNs);
        steps.add(openStep);
        return openStep;
    }

    /** Closes the open step and returns it; null if no step is open. Idempotent. */
    public StepMetrics endStep() {
        return endStep(System.nanoTime());
    }

    StepMetrics endStep(long nowNs) {
        if (openStep == null) return null;
        StepMetrics closed = openStep;
        closed.close(nowNs);
        openStep = null;
        return closed;
    }

    /** Ends the run: closes any open step and fixes the total run time. */
    public void finish() {
        finish(System.nanoTime());
    }

    void finish(long nowNs) {
        endStep(nowNs);
        if (runEndNs < 0) runEndNs = nowNs;
    }

    public long getTotalRunMs() { return runEndNs < 0 ? -1 : toMs(runEndNs - runStartNs); }

    public long getPlannerMs() { return plannerNs < 0 ? -1 : toMs(plannerNs); }

    public long getLlmSpanMs() {
        return firstLlmStartNs < 0 ? -1 : toMs(lastLlmEndNs - firstLlmStartNs);
    }

    public List<StepMetrics> getSteps() { return List.copyOf(steps); }

    /** The step whose executor returned "complete", or null. */
    public StepMetrics getFinalVerificationStep() {
        for (int i = steps.size() - 1; i >= 0; i--)
            if (steps.get(i).isFinalVerification()) return steps.get(i);
        return null;
    }

    /** Final timing summary table. */
    public String formatSummary() {
        StringBuilder sb = new StringBuilder();
        String rule = "━".repeat(58);
        sb.append('\n').append(rule).append('\n')
          .append("⏱️  TIMING SUMMARY").append('\n')
          .append(rule).append('\n');
        sb.append(String.format("%-28s %s%n", "Total run (end-to-end):", ms(getTotalRunMs())));
        sb.append(String.format("%-28s %s%n", "Initial planner LLM:", ms(getPlannerMs())));
        sb.append(String.format("%-28s %s (%d LLM calls)%n", "First→last LLM call span:",
            ms(getLlmSpanMs()), llmCalls));
        sb.append(String.format("%-28s %d%n", "Steps:", steps.size()));
        sb.append(rule).append('\n');
        sb.append(String.format("%-14s %12s %10s %6s%n", "Stage", "Total", "Avg", "Runs"));
        for (Stage s : Stage.values()) {
            long total = 0;
            int runs = 0;
            for (StepMetrics st : steps) {
                long v = st.getStageMs(s);
                if (v >= 0) { total += v; runs++; }
            }
            sb.append(String.format("%-14s %12s %10s %6d%n", s.label(),
                runs == 0 ? "-" : total + "ms", runs == 0 ? "-" : (total / runs) + "ms", runs));
        }
        long stepSum = 0;
        int closedSteps = 0;
        for (StepMetrics st : steps) {
            if (st.getTotalMs() >= 0) { stepSum += st.getTotalMs(); closedSteps++; }
        }
        sb.append(String.format("%-14s %12s %10s %6d%n", "Step total",
            closedSteps == 0 ? "-" : stepSum + "ms",
            closedSteps == 0 ? "-" : (stepSum / closedSteps) + "ms", closedSteps));
        long cacheHits = steps.stream().filter(StepMetrics::isEmbeddingCached).count();
        sb.append(String.format("%-28s %d%n", "Embedding cache hits:", cacheHits));
        long smallSkips = steps.stream().filter(StepMetrics::isEmbeddingSkipped).count();
        sb.append(String.format("%-28s %d%n", "Embedding skipped (small):", smallSkips));
        sb.append(rule).append('\n');
        StepMetrics fin = getFinalVerificationStep();
        sb.append(String.format("%-28s %s%n", "Final verification:",
            fin == null ? "n/a — run did not reach complete"
                        : ms(fin.getTotalMs()) + " (step " + fin.getStep() + ")"));
        sb.append(rule);
        return sb.toString();
    }

    private static String ms(long v) {
        return v < 0 ? "n/a" : v + "ms";
    }

    private static long toMs(long nanos) {
        return Math.round(nanos / 1_000_000.0);
    }
}
