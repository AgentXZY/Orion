package com.web_auto.self_test.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.web_auto.orion.model.RunMetrics;
import com.web_auto.orion.model.RunMetrics.Stage;
import com.web_auto.orion.model.RunMetrics.StepMetrics;

/** Pure unit tests for latency telemetry (deterministic clock values). */
class RunMetricsTest {

	private static final long MS = 1_000_000L;

	@Test
	void stepLineShowsEveryStageAndSkippedVision() {
		RunMetrics run = new RunMetrics(0);
		StepMetrics s = run.startStep(2, 0);
		s.add(Stage.DOM, 35 * MS);
		s.add(Stage.EMBEDDING, 180 * MS);
		s.add(Stage.EXECUTOR_LLM, 490 * MS);
		s.add(Stage.ACTION, 85 * MS);
		run.endStep(2410 * MS);

		assertEquals("⏱️ Step 2: 2410ms [DOM: 35ms | Vision: skipped | Embed: 180ms | LLM: 490ms | Act: 85ms]",
				s.formatLine());
	}

	@Test
	void replanAppearsOnlyWhenItHappened() {
		RunMetrics run = new RunMetrics(0);
		StepMetrics s = run.startStep(1, 0);
		s.add(Stage.REPLAN, 700 * MS);
		s.add(Stage.REPLAN, 300 * MS); // accumulates
		run.endStep(1500 * MS);
		assertTrue(s.formatLine().endsWith("| Replan: 1000ms]"), s.formatLine());
	}

	@Test
	void endStepIsIdempotentAndStartStepClosesThePreviousStep() {
		RunMetrics run = new RunMetrics(0);
		StepMetrics first = run.startStep(1, 0);
		run.startStep(2, 100 * MS); // closes step 1
		assertEquals(100, first.getTotalMs());

		StepMetrics second = run.endStep(400 * MS);
		assertEquals(300, second.getTotalMs());
		assertNull(run.endStep(900 * MS));
		assertEquals(300, second.getTotalMs()); // unchanged
	}

	@Test
	void summaryHasTotalsAveragesSpanAndFinalVerification() {
		RunMetrics run = new RunMetrics(0);
		run.recordPlanner(0, 1200 * MS);

		StepMetrics s1 = run.startStep(1, 1500 * MS);
		s1.add(Stage.DOM, 40 * MS);
		s1.add(Stage.VISION, 1600 * MS);
		s1.add(Stage.EXECUTOR_LLM, 500 * MS);
		run.recordLlmCall(2000 * MS, 2500 * MS);

		StepMetrics s2 = run.startStep(2, 4000 * MS);
		s2.add(Stage.DOM, 20 * MS);
		s2.add(Stage.EXECUTOR_LLM, 300 * MS);
		run.recordLlmCall(4100 * MS, 4400 * MS);
		s2.markFinalVerification();
		run.endStep(4600 * MS);
		run.finish(5000 * MS);

		assertEquals(5000, run.getTotalRunMs());
		assertEquals(1200, run.getPlannerMs());
		assertEquals(4400, run.getLlmSpanMs()); // first planner start → last executor end
		assertSame(s2, run.getFinalVerificationStep());

		String summary = run.formatSummary();
		assertTrue(summary.contains("5000ms"), summary);
		assertTrue(summary.contains("(3 LLM calls)"), summary);
		assertTrue(summary.matches("(?s).*DOM\\s+60ms\\s+30ms\\s+2.*"), summary);
		assertTrue(summary.matches("(?s).*Vision\\s+1600ms\\s+1600ms\\s+1.*"), summary); // avg over runs only
		assertTrue(summary.matches("(?s).*Act\\s+-\\s+-\\s+0.*"), summary);
		assertTrue(summary.contains("600ms (step 2)"), summary);
	}

	@Test
	void summaryWithoutCompleteSaysNotApplicable() {
		RunMetrics run = new RunMetrics(0);
		run.startStep(1, 0);
		run.finish(10 * MS);
		assertNull(run.getFinalVerificationStep());
		assertTrue(run.formatSummary().contains("n/a — run did not reach complete"));
		assertEquals(-1, run.getLlmSpanMs());
	}
}
