package com.web_auto.self_test.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

//If the incoming JSON contains fields that do not exist as 
//variables in my Java class, ignore them completely instead of crashing.

@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentAction {

	private String action;
	private String uid;
	private String value;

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

}