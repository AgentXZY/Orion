package com.web_auto.self_test.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One step of the planner's plan: the planner → executor contract.
 * expectedOutcome is the observable evidence that the step succeeded,
 * used by the executor to judge whether the step is done.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PlanStep {

	private String instruction;

	@JsonAlias({ "expected_outcome", "expected" })
	private String expectedOutcome;

	public PlanStep() {
	}

	public PlanStep(String instruction, String expectedOutcome) {
		this.instruction = instruction;
		this.expectedOutcome = expectedOutcome;
	}

	public String getInstruction() {
		return instruction;
	}

	public void setInstruction(String instruction) {
		this.instruction = instruction;
	}

	public String getExpectedOutcome() {
		return expectedOutcome;
	}

	public void setExpectedOutcome(String expectedOutcome) {
		this.expectedOutcome = expectedOutcome;
	}

	@Override
	public String toString() {
		return instruction + (expectedOutcome == null || expectedOutcome.isBlank() ? "" : " ⇒ " + expectedOutcome);
	}
}
