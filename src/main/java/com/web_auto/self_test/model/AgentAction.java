package com.web_auto.self_test.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

//If the incoming JSON contains fields that do not exist as
//variables in my Java class, ignore them completely instead of crashing.

@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentAction {

	/** Step-status values reported by the executor. */
	public static final String STATUS_IN_PROGRESS = "in_progress"; // more actions needed for this step
	public static final String STATUS_FINAL = "final";             // this action should finish the step
	public static final String STATUS_ALREADY_DONE = "already_done"; // step outcome already visible, no action
	public static final String STATUS_BLOCKED = "blocked";         // step cannot be done -> replan

	private String action;
	@JsonAlias({ "id", "element" })
	private String uid;
	private String value;

	// Optional fields (added for the planner/executor feedback loop)
	private String reasoning;
	/** Visible text/label of the element when it is not in the element list (Java finds it). */
	@JsonAlias({ "text", "target_text" })
	private String target;
	@JsonAlias({ "step_status", "status" })
	private String stepStatus;

	public AgentAction() {
	}

	public String getAction() {
		return action;
	}

	public String getUid() {
		return uid;
	}

	public String getValue() {
		return value;
	}

	public void setAction(String action) {
		this.action = action;
	}

	public void setUid(String uid) {
		this.uid = uid;
	}

	public void setValue(String value) {
		this.value = value;
	};

	public String getTarget() {
		return target;
	}

	public void setTarget(String target) {
		this.target = target;
	}

	public String getReasoning() {
		return reasoning;
	}

	public void setReasoning(String reasoning) {
		this.reasoning = reasoning;
	}

	/** Normalised step status; defaults to "final" when the model omits it (legacy behaviour). */
	public String getStepStatus() {
		if (stepStatus == null || stepStatus.isBlank())
			return STATUS_FINAL;
		return stepStatus.trim().toLowerCase();
	}

	public void setStepStatus(String stepStatus) {
		this.stepStatus = stepStatus;
	}

}
