package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.orion.model.AgentAction;
import com.web_auto.orion.model.DomElement;
import com.web_auto.orion.model.PlanStep;
import com.web_auto.orion.service.LlmClient;

/** Pure unit tests: no Spring context, no network, no browser. */
class LlmClientTest {

	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void extractJsonHandlesFencesProseAndTrailingObjects() {
		assertEquals("{\"a\":1}", LlmClient.extractJson("```json\n{\"a\":1}\n```"));
		assertEquals("{\"a\":1}", LlmClient.extractJson("Sure! Here you go: {\"a\":1} hope it helps"));
		assertEquals("{\"a\":1}", LlmClient.extractJson("{\"a\":1}{\"b\":2}"));
		// braces inside strings must not break depth counting
		assertEquals("{\"v\":\"x}y{\"}", LlmClient.extractJson("{\"v\":\"x}y{\"}"));
		assertEquals("", LlmClient.extractJson("no json here"));
		assertEquals("", LlmClient.extractJson("{\"truncated\": "));
	}

	@Test
	void parsesStructuredAndLegacyPlans() throws Exception {
		LlmClient client = new LlmClient();

		List<PlanStep> structured = client.parsePlanSteps(mapper.readTree("""
				{"url":"https://x.com","steps":[
				  {"instruction":"Click search","expected_outcome":"Search box focused"},
				  {"instruction":"Fill query"}]}
				"""));
		assertEquals(2, structured.size());
		assertEquals("Click search", structured.get(0).getInstruction());
		assertEquals("Search box focused", structured.get(0).getExpectedOutcome());

		List<PlanStep> legacy = client.parsePlanSteps(mapper.readTree("{\"plan\":[\"a\",\"b\",\"c\"]}"));
		assertEquals(3, legacy.size());
		assertEquals("b", legacy.get(1).getInstruction());
	}

	@Test
	void translatesShortIdsAndDefaultsStepStatus() throws Exception {
		LlmClient client = new LlmClient();
		DomElement button = element("uuid-1", "button", "Add to Cart");
		DomElement input = element("uuid-2", "input", "Search");
		client.buildElementList(List.of(button, input), List.of());

		// input (relevance) order is kept, not re-sorted by tag: button is E1, input is E2
		AgentAction a = client.parseAction("{\"action\":\"click\",\"uid\":\"E1\",\"value\":\"\"}");
		assertEquals("uuid-1", a.getUid());
		assertEquals(AgentAction.STATUS_FINAL, a.getStepStatus()); // legacy default

		AgentAction b = client.parseAction("{\"action\":\"fill\",\"id\":\"e2\",\"value\":\"x\",\"step_status\":\"In_Progress\"}");
		assertEquals("uuid-2", b.getUid());
		assertEquals(AgentAction.STATUS_IN_PROGRESS, b.getStepStatus());

		AgentAction unknown = client.parseAction("{\"action\":\"click\",\"uid\":\"E99\"}");
		assertTrue(unknown.getUid().isEmpty());
	}

	@Test
	void visionElementsAreMarkedInElementList() throws Exception {
		LlmClient client = new LlmClient();
		DomElement dom = element("uuid-1", "button", "Add to Cart");
		DomElement vision = element("vision-abc", "vision", "Play");
		vision.setSource("mirage");

		var arr = mapper.readTree(client.buildElementList(List.of(dom, vision), List.of()));
		assertTrue(arr.get(0).path("source").isMissingNode());
		assertEquals("vision", arr.get(1).path("source").asText());
		assertEquals("vision-abc", client.parseAction("{\"action\":\"click\",\"uid\":\"E2\"}").getUid());
	}

	@Test
	void searchEngineStartPagesAndNonComOfficialSitesAreAccepted() {
		// DuckDuckGo (the planner's "unsure" start page) must not be overridden by the fallback
		assertTrue(LlmClient.urlMatchesGoal("https://duckduckgo.com", "Download TLauncher for Windows"));
		assertTrue(LlmClient.urlMatchesGoal("https://tlauncher.org", "Download TLauncher for Windows"));
		assertTrue(LlmClient.urlMatchesGoal("https://www.goindigo.in", "Book an IndiGo flight to Delhi"));
		assertTrue(!LlmClient.urlMatchesGoal("https://example.com", "Book an IndiGo flight to Delhi"));
	}

	@Test
	void parsesPreflightVerdictsAndFailsOpen() {
		var ok = LlmClient.parsePreflight("{\"ok\":true,\"missing\":[],\"reason\":\"all present\"}");
		assertTrue(ok.ok());
		assertTrue(ok.missing().isEmpty());

		var missing = LlmClient.parsePreflight(
				"```json\n{\"ok\":false,\"missing\":[\"Spring Web\",\" \"],\"reason\":\"not added\"}\n```");
		assertTrue(!missing.ok());
		assertEquals(List.of("Spring Web"), missing.missing());

		// ok=false without a list still explains why
		var noList = LlmClient.parsePreflight("{\"ok\":false,\"reason\":\"Java 17 not selected\"}");
		assertEquals(List.of("Java 17 not selected"), noList.missing());

		// unreadable output must never block the run
		assertTrue(LlmClient.parsePreflight("sorry, I cannot help").ok());
		assertTrue(LlmClient.parsePreflight(null).ok());
	}

	@Test
	void emptyPlanIsExhausted() {
		LlmClient client = new LlmClient();
		assertTrue(client.isPlanExhausted()); // empty plan
		client.resetPlan();
		assertEquals("No plan", client.getCurrentPlanStep());
	}

	private static DomElement element(String uid, String tag, String text) {
		DomElement e = new DomElement();
		e.setUid(uid);
		e.setTag(tag);
		e.setText(text);
		return e;
	}

	@Test
	void preflightPromptUsesLiveStateOnlyAndIncludesInputValues() {
		String prompt = LlmClient.buildPreflightPrompt("Spring Boot app with Spring Web, group vinam.test",
				"GENERATE", "Title: Spring Initializr", List.of("Maven", "Java"),
				List.of("Group = vinam.test", "Artifact = demo", "Package name = vinam.test.demo"),
				List.of("Spring Boot = 4.0.11", "Language = Java"), List.of("spring web", "lombok"));
		assertTrue(prompt.contains("Group = vinam.test; Artifact = demo; Package name = vinam.test.demo"));
		assertTrue(prompt.contains("(group = option): Spring Boot = 4.0.11; Language = Java"));
		assertTrue(prompt.contains("(e.g. added dependencies): spring web, lombok"));
		assertTrue(prompt.contains("Do NOT rely on any recent actions log"));
		assertTrue(prompt.contains("Judge ONLY from the live page state"));
		assertTrue(prompt.contains("Only requirements EXPLICITLY stated in"));
		assertTrue(prompt.contains("site default the goal does not mention"));
		assertTrue(!prompt.contains("Recent actions:"));
		String empty = LlmClient.buildPreflightPrompt("g", "Submit", "", List.of(), List.of(), null, null);
		assertTrue(empty.contains("Live input field values (label = value): None"));
		assertTrue(empty.contains("(group = option): None"));
	}
}
