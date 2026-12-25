package com.web_auto.self_test.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;
import com.web_auto.self_test.model.PlanStep;

/**
 * LlmClient v4 — planner + executor with a feedback loop.
 *
 * 1. SHORT ID MAP: The LLM never sees UUIDs. Every snapshot builds a fresh
 * E1/E2/E3... → real UUID map. The LLM returns "E3", we swap the real UUID back
 * before Playwright touches it. This eliminates UUID hallucination.
 *
 * 2. PLANNER (PLANNER_MODEL): {@link #plan} produces a start URL and a list of
 * {@link PlanStep}s (instruction + expected outcome). It is called once at
 * bootstrap and again whenever the execution loop decides to replan; on a
 * replan it sees the current page state, history and the failure reason.
 *
 * 3. EXECUTOR (LLM_MODEL): {@link #getNextAction} picks one browser action for
 * the current plan step and reports a step status (in_progress / final /
 * already_done / blocked) so the loop only advances the plan on evidence.
 */
@Service
public class LlmClient {

	private static final int MAX_ATTEMPTS = 3;
	private static final int HISTORY_WINDOW = 12;

	private final ObjectMapper mapper = new ObjectMapper();
	private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

	@Value("${API_URL}")
	private String apiUrl;

	@Value("${API_KEY}")
	private String apiKey;

	@Value("${LLM_MODEL}")
	private String llmModel; // executor — cheap, runs every step

	@Value("${PLANNER_MODEL}")
	private String plannerModel; // planner — smart, runs at bootstrap and on replans

	/** Send response_format=json_object. Disable for models/routes that reject it. */
	@Value("${aether.llm.json-mode:true}")
	private boolean jsonMode;

	/**
	 * Reasoning effort sent with executor calls (per-step click/fill: keep them fast).
	 * "none" disables reasoning tokens on OpenRouter; "minimal"/"low"/... pass through as-is.
	 * The planner keeps the provider default. Blank = don't send the field.
	 */
	@Value("${aether.llm.executor-reasoning-effort:none}")
	private String executorReasoningEffort = "none";

	@Value("${aether.llm.timeout-seconds:60}")
	private int timeoutSeconds;

	/** Max elements shown to the executor per step. */
	@Value("${aether.llm.max-elements:40}")
	private int maxElements = 40;

	// Short-ID → real UUID for current snapshot. Rebuilt every call.
	private final Map<String, String> shortIdToUid = new HashMap<>();

	// Current plan. Replaced on every (re)plan.
	private List<PlanStep> plan = new ArrayList<>();
	private int planStep = 0;

	public void resetPlan() {
		plan = new ArrayList<>();
		planStep = 0;
		shortIdToUid.clear();
	}

	// ── Planner ─────────────────────────────────────────────────────────────────

	/**
	 * Creates (bootstrap) or revises (replan) the plan.
	 *
	 * @param failureReason null for the initial plan; otherwise why we are replanning
	 * @return URL to navigate to, or "" to stay on the current page
	 */
	public String plan(String goal, String currentUrl, String pageState, List<DomElement> elements,
			List<String> executionHistory, String failureReason) throws Exception {
		boolean isBootstrap = failureReason == null;
		String prompt = buildPlannerPrompt(goal, currentUrl, pageState, labelsOnly(elements),
				recentHistory(executionHistory), failureReason);

		System.out.println("🧠 Planner model: " + plannerModel + (isBootstrap ? " (initial plan)" : " (REPLAN)"));
		String raw = callLlm(prompt, plannerModel, null); // planner: provider-default reasoning

		JsonNode node = mapper.readTree(raw);
		List<PlanStep> steps = parsePlanSteps(node);
		String url = node.path("url").asText("").trim();

		if (isBootstrap) {
			// Sanity check: extract key nouns from goal and verify URL contains
			// at least one of them. If not, fall back to a DuckDuckGo search.
			if (url.isBlank() || !urlMatchesGoal(url, goal)) {
				System.out.println("⚠️  Planner URL '" + url
						+ "' doesn't match goal keywords — falling back to DuckDuckGo search.");
				steps.add(0, new PlanStep("Fill the search box with '" + goal + "'",
						"Search results for the query are shown"));
				steps.add(1, new PlanStep("Click the most relevant search result",
						"The relevant website is open"));
				url = "https://duckduckgo.com";
			}
		}

		if (steps.isEmpty())
			steps.add(new PlanStep("Complete the goal: " + goal, "The goal is visibly achieved"));

		plan = steps;
		planStep = 0;

		System.out.println("📋 Plan (" + plan.size() + " steps):");
		for (int i = 0; i < plan.size(); i++)
			System.out.println("   " + (i + 1) + ". " + plan.get(i));
		if (!url.isBlank())
			System.out.println("🌐 Planner URL: " + url);
		return url;
	}

	/** Accepts {"steps":[{instruction,expected_outcome}]} or legacy {"plan":["..."]}. */
	List<PlanStep> parsePlanSteps(JsonNode node) {
		List<PlanStep> steps = new ArrayList<>();
		JsonNode arr = node.has("steps") ? node.get("steps") : node.get("plan");
		if (arr == null || !arr.isArray())
			return steps;
		for (JsonNode s : arr) {
			if (s.isTextual()) {
				steps.add(new PlanStep(s.asText(), ""));
			} else if (s.isObject()) {
				PlanStep p = mapper.convertValue(s, PlanStep.class);
				if (p.getInstruction() == null && s.has("step"))
					p.setInstruction(s.get("step").asText());
				if (p.getInstruction() != null && !p.getInstruction().isBlank())
					steps.add(p);
			}
		}
		return steps;
	}

	// ── Executor ────────────────────────────────────────────────────────────────

	public AgentAction getNextAction(String goal, String currentUrl, String pageState, List<DomElement> elements,
			List<String> executionHistory, String lastResult) throws Exception {

		String elemJson = buildElementList(elements, executionHistory);

		String currentStep;
		String expected;
		if (isPlanExhausted()) {
			currentStep = "All plan steps are done. Check PAGE STATE: if the goal is achieved return complete, otherwise return replan.";
			expected = "The overall goal is visibly achieved";
		} else {
			PlanStep s = plan.get(planStep);
			currentStep = "(" + (planStep + 1) + "/" + plan.size() + ") " + s.getInstruction();
			expected = s.getExpectedOutcome() == null || s.getExpectedOutcome().isBlank() ? "(not specified)"
					: s.getExpectedOutcome();
		}

		String promptText = buildExecutorPrompt(goal, currentUrl, currentStep, expected, pageState,
				lastResult == null ? "None" : lastResult, recentHistory(executionHistory), elemJson);

		String raw = callLlm(promptText, llmModel, executorReasoningEffort);
		return parseAction(raw);
	}

	// ── Pre-flight verification ─────────────────────────────────────────────────

	/** Verdict of a pre-flight check. ok=false lists what is missing or wrong. */
	public record PreflightResult(boolean ok, List<String> missing, String reason) {}

	/**
	 * One lightweight check before a terminal action (Generate, Submit, Checkout, ...):
	 * does the LIVE page satisfy EVERY requirement of the user's goal? Deliberately gets no
	 * action history: an earlier "added X" may have been undone by a later toggle, so only the
	 * current page counts. Uses the executor model and its reasoning effort (default "none")
	 * so it stays fast. Throws on transport errors (the caller decides).
	 */
	public PreflightResult verifyBeforeTerminal(String goal, String actionLabel, String pageState,
			List<String> selectedLabels, List<String> liveFieldValues, List<String> liveSelections,
			List<String> confirmedItems) throws Exception {
		String prompt = buildPreflightPrompt(goal, actionLabel, pageState, selectedLabels, liveFieldValues,
				liveSelections, confirmedItems);
		return parsePreflight(callLlm(prompt, llmModel, executorReasoningEffort));
	}

	static String buildPreflightPrompt(String goal, String actionLabel, String pageState,
			List<String> selectedLabels, List<String> liveFieldValues, List<String> liveSelections,
			List<String> confirmedItems) {
		return """
				You verify a web automation run right before it clicks a final button.

				USER GOAL: %s
				BUTTON ABOUT TO BE CLICKED: %s

				LIVE PAGE STATE (read from the page right now):
				%s

				Live input field values (label = value): %s
				Live checked options, read from the DOM (group = option): %s
				Items confirmed listed on the page right now (e.g. added dependencies): %s
				Currently selected/checked elements: %s

				Judge ONLY from the live page state above. Do NOT rely on any recent actions log or on what was
				done earlier: an item that was added may have been removed again, so only what the page shows
				NOW counts as selected, added or filled. The live checked options and confirmed items are
				authoritative: "Spring Boot = 4.0.11" means 4.0.11 IS selected even though other versions are also
				listed in the page text, and a confirmed item IS added.
				Compare the USER GOAL with this live evidence and list every requirement of the goal (items,
				versions, options, values, names) that is missing or wrong. Only requirements EXPLICITLY stated in
				the USER GOAL count: a site default the goal does not mention (e.g. a Java version, packaging or
				configuration format when the goal names none) is never missing or wrong — do not report it.
				Only report what the live evidence contradicts or lacks.

				Return ONLY valid JSON:
				{"ok": true, "missing": [], "reason": "one short sentence"}
				or
				{"ok": false, "missing": ["Spring Web dependency"], "reason": "one short sentence"}
				""".formatted(goal, actionLabel, pageState,
				liveFieldValues == null || liveFieldValues.isEmpty() ? "None" : String.join("; ", liveFieldValues),
				liveSelections == null || liveSelections.isEmpty() ? "None" : String.join("; ", liveSelections),
				confirmedItems == null || confirmedItems.isEmpty() ? "None" : String.join(", ", confirmedItems),
				selectedLabels == null || selectedLabels.isEmpty() ? "None" : String.join(", ", selectedLabels));
	}

	/**
	 * Parses the pre-flight verdict. Anything unreadable counts as ok: a broken
	 * verifier must never block the run.
	 */
	static PreflightResult parsePreflight(String raw) {
		try {
			JsonNode node = new ObjectMapper().readTree(extractJson(raw));
			List<String> missing = new ArrayList<>();
			node.path("missing").forEach(m -> {
				if (!m.asText("").isBlank()) missing.add(m.asText().trim());
			});
			boolean ok = node.path("ok").asBoolean(missing.isEmpty());
			if (!ok && missing.isEmpty()) missing.add(node.path("reason").asText("requirement not met"));
			return new PreflightResult(ok, ok ? List.of() : missing, node.path("reason").asText(""));
		} catch (Exception e) {
			return new PreflightResult(true, List.of(), "unparseable verifier output");
		}
	}

	/** Parses executor JSON and translates the short ID back to the real UUID. */
	AgentAction parseAction(String raw) throws Exception {
		AgentAction action = mapper.readValue(raw, AgentAction.class);

		String shortId = action.getUid();
		if (shortId != null && shortId.trim().toUpperCase().matches("E\\d+")) {
			String realUid = shortIdToUid.get(shortId.trim().toUpperCase());
			if (realUid != null) {
				System.out.println("🔑 " + shortId + " → " + realUid);
				action.setUid(realUid);
			} else {
				System.out.println("⚠️  Unknown id '" + shortId + "' — clearing");
				action.setUid("");
			}
		}
		if (action.getReasoning() != null && !action.getReasoning().isBlank())
			System.out.println("💭 " + action.getReasoning());
		return action;
	}

	/** Call after a verified step to advance the plan. */
	public void advancePlanStep() {
		if (planStep < plan.size())
			planStep++;
	}

	public boolean isPlanExhausted() {
		return planStep >= plan.size();
	}

	public String getCurrentPlanStep() {
		if (plan.isEmpty())
			return "No plan";
		if (planStep >= plan.size())
			return "Plan complete — awaiting verification of the goal";
		return "Step " + (planStep + 1) + "/" + plan.size() + ": " + plan.get(planStep);
	}

	// ── HTTP ────────────────────────────────────────────────────────────────────

	/** Marker for errors worth retrying (rate limits, server errors, malformed output). */
	private static class RetryableLlmException extends IOException {
		RetryableLlmException(String msg) {
			super(msg);
		}
	}

	/** @param reasoningEffort e.g. "low"; null/blank leaves the provider's default reasoning */
	private String callLlm(String prompt, String model, String reasoningEffort) throws Exception {
		Map<String, Object> message = new HashMap<>();
		message.put("role", "user");
		message.put("content", prompt);

		Map<String, Object> body = new HashMap<>();
		body.put("model", model);
		if (jsonMode)
			body.put("response_format", Map.of("type", "json_object"));
		if (reasoningEffort != null && !reasoningEffort.isBlank())
			body.put("reasoning", Map.of("effort", reasoningEffort.trim()));
		body.put("messages", List.of(message));

		String bodyJson = mapper.writeValueAsString(body);

		HttpRequest request = HttpRequest.newBuilder().uri(URI.create(apiUrl))
				.timeout(Duration.ofSeconds(timeoutSeconds))
				.header("Content-Type", "application/json").header("Authorization", "Bearer " + apiKey)
				.POST(HttpRequest.BodyPublishers.ofString(bodyJson)).build();

		IOException last = null;
		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			try {
				HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
				int code = response.statusCode();
				if (code == 429 || code >= 500)
					throw new RetryableLlmException("LLM API error " + code + ": " + abbreviate(response.body()));
				if (code != 200) // 4xx other than 429: a request problem, retrying won't help
					throw new RuntimeException("LLM API error " + code + ": " + abbreviate(response.body()));

				var root = mapper.readTree(response.body());
				String content = root.path("choices").path(0).path("message").path("content").asText("").trim();
				String raw = extractJson(content);
				if (raw.isEmpty())
					throw new RetryableLlmException("LLM returned no JSON object: " + abbreviate(content));
				mapper.readTree(raw); // validate — a JsonProcessingException is an IOException, so it retries

				System.out.println("🤖 LLM Response: " + raw);
				return raw;
			} catch (IOException e) { // includes timeouts, malformed JSON and RetryableLlmException
				last = e;
				System.out.println("⚠️  LLM attempt " + attempt + "/" + MAX_ATTEMPTS + " failed: "
						+ abbreviate(String.valueOf(e.getMessage())));
				if (attempt < MAX_ATTEMPTS)
					Thread.sleep(1000L * attempt * attempt);
			}
		}
		throw last;
	}

	/**
	 * Extracts the first complete JSON object from model output: strips markdown
	 * fences and any leading prose, and ignores braces inside JSON strings.
	 * Returns "" if no object is found.
	 */
	static String extractJson(String content) {
		if (content == null)
			return "";
		int start = content.indexOf('{');
		if (start < 0)
			return "";
		int depth = 0;
		boolean inString = false, escaped = false;
		for (int i = start; i < content.length(); i++) {
			char c = content.charAt(i);
			if (inString) {
				if (escaped)
					escaped = false;
				else if (c == '\\')
					escaped = true;
				else if (c == '"')
					inString = false;
				continue;
			}
			if (c == '"')
				inString = true;
			else if (c == '{')
				depth++;
			else if (c == '}' && --depth == 0) {
				String json = content.substring(start, i + 1);
				if (!content.substring(i + 1).replace("```", "").isBlank())
					System.out.println("⚠️  Extra text after first JSON object — using first object only");
				return json;
			}
		}
		return ""; // unbalanced (truncated output)
	}

	private static String abbreviate(String s) {
		if (s == null)
			return "";
		s = s.replaceAll("\\s+", " ");
		return s.length() > 300 ? s.substring(0, 300) + "..." : s;
	}

	// ── Prompt building blocks ──────────────────────────────────────────────────

	/** Ranks, caps and short-IDs the snapshot; rebuilds the short-ID map. */
	String buildElementList(List<DomElement> elements, List<String> executionHistory) throws Exception {
		shortIdToUid.clear();
		List<Map<String, Object>> compactElements = new ArrayList<>();

		// Rank by tag (stable sort keeps the embedding order within a tag group).
		// Inputs are NOT demoted after a fill any more: that pushed later form fields
		// and dialog search boxes out of the capped list.
		List<DomElement> sorted = new ArrayList<>(elements);
		// Order: open popup items → visible elements → off-screen elements; relevance order within each group
		sorted.sort((a, b) -> Integer.compare(displayScore(b), displayScore(a)));

		// Cap — small models lose focus with very long lists
		List<DomElement> capped = sorted.size() > maxElements ? sorted.subList(0, maxElements) : sorted;

		for (int i = 0; i < capped.size(); i++) {
			DomElement e = capped.get(i);
			String shortId = "E" + (i + 1);
			shortIdToUid.put(shortId, e.getUid());

			String label = bestLabel(e);
			if (label.isBlank())
				continue;

			Map<String, Object> compact = new LinkedHashMap<>();
			compact.put("id", shortId);
			compact.put("tag", e.getTag() != null ? e.getTag() : "");
			compact.put("label", label);
			if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank())
				compact.put("placeholder", e.getPlaceholder());
			if (e.getValue() != null && !e.getValue().isBlank() && !e.getValue().equals(label))
				compact.put("value", e.getValue()); // current field content
			if (e.getHref() != null && !e.getHref().isBlank())
				compact.put("href", e.getHref().length() > 70 ? e.getHref().substring(0, 70) + "..." : e.getHref());
			if (e.isSelected())
				compact.put("selected", true);
			if (e.isInPopup())
				compact.put("popup", true);
			if (e.isOffscreen())
				compact.put("offscreen", true);
			if ("mirage".equals(e.getSource()))
				compact.put("source", "vision"); // detected from the screenshot, no DOM node
			compactElements.add(compact);
		}
		return mapper.writeValueAsString(compactElements);
	}

	/** Planner view of the page: labels only, no IDs (the planner never targets elements). */
	private String labelsOnly(List<DomElement> elements) {
		if (elements == null || elements.isEmpty())
			return "None";
		List<String> labels = new ArrayList<>();
		for (DomElement e : elements) {
			String label = bestLabel(e);
			if (!label.isBlank())
				labels.add(e.getTag() + ": " + label + (e.isSelected() ? " [selected]" : ""));
			if (labels.size() >= 30)
				break;
		}
		return String.join("; ", labels);
	}

	private String recentHistory(List<String> history) {
		if (history == null || history.isEmpty())
			return "None";
		List<String> recent = history.size() > HISTORY_WINDOW ? history.subList(history.size() - HISTORY_WINDOW, history.size())
				: history;
		return String.join(" → ", recent);
	}

	// ── Prompts ─────────────────────────────────────────────────────────────────

	private String buildPlannerPrompt(String goal, String currentUrl, String pageState, String elementLabels,
			String historyStr, String failureReason) {
		String context;
		if (failureReason == null) {
			context = "The browser is empty. Choose the best starting URL.";
		} else {
			context = """
					This is a REPLAN: the previous plan failed or got stuck.
					REASON: %s
					CURRENT URL: %s
					PAGE STATE:
					%s
					VISIBLE ELEMENTS: %s
					HISTORY (oldest → newest): %s

					Build a new plan that starts from the CURRENT page. Do not repeat steps that are already done.
					Do not repeat an approach that already failed — try a different element, path or site.
					Elements marked [selected] are already selected — do not plan steps for them.
					If the goal asks for an option the site does not offer, use the closest available option
					that keeps the goal's intent and state this in the instruction.
					"""
					.formatted(failureReason, currentUrl, pageState, elementLabels, historyStr);
		}

		return """
				You are an expert web automation PLANNER. An executor model will carry out your plan one step at a time in a real browser.

				GOAL: "%s"

				%s
				Rules:
				- Each step must be exactly one browser action (click, type/fill, press key, select, etc.).
				- Be specific about which field or button to interact with.
				- For search boxes: clearly say "Click the main search input" (not the microphone or voice search).
				- For product pages: clearly say "Click the Add to Cart button" or "Click the Buy Now button".
				- For forms with multiple similar fields (From/To, Group/Artifact, etc.): be very explicit.
				- For adding multiple items (dependencies, products, etc.): treat each addition as separate steps.
				- Typing into a search box submits it automatically; do not add a separate "press Enter" step after it.
				- Typing focuses the field itself: never add a separate "click the input/search box" step before typing.
				- Before a final action (Generate, Download, Submit, Buy, Book), add no step that changes already-made choices.
				- Avoid vague steps like "Wait for page to load". Instead, move directly to the next useful action.
				- For every step give "expected_outcome": short, observable evidence on the page that the step worked
				  (URL/page change, visible text, field value, item in cart, download started).
				- Maximum 12 steps.
				- Never plan entering payment/card details or personal data. Unless the goal explicitly says to
				  buy/book/pay, end the plan at the results or review page (e.g. flight search results, cart).
				  If it does, the last step is clicking the final button; the user will be asked to confirm it.
				- End when the goal is achieved (item in cart, video playing, file downloaded, form submitted, etc.).
				- Include EVERY step needed to reach the final goal (e.g., if the goal is to play a video or open a product,
				  include clicking the search result as an explicit step—do not stop the plan at typing the search query).
				- "url": the page to start from. For a REPLAN use "" to stay on the current page.
				- Navigate directly to the official website URL whenever known—including non-.com TLDs like .org, .in, .io,
				  or .dev (e.g., https://www.goindigo.in, https://tlauncher.org, https://start.spring.io). Only when genuinely
				  unsure of the official domain, start at https://duckduckgo.com instead of Google Search.
				- Keep each plan step atomic (one UI interaction per step). Never bundle clicking a button that opens a
				  modal/dialog/menu together with typing or selecting items inside that modal—always make opening the modal
				  its own separate step.
				- When a step types into a UI search box, dropdown filter or modal, use the human-readable name shown in
				  the UI (e.g. "Spring Web" or just "web"), NEVER internal Maven/npm artifact IDs or package names
				  (e.g. not "spring-boot-starter-web").
				- Do NOT invent steps to click 'Options', 'More Options', 'Show Options', 'Advanced', or 'Menu' toggles
				  unless you know that toggle exists on this site and hides a needed control (on start.spring.io,
				  Language and Spring Boot version are visible by default—no expand step). Preserve EVERY
				  user-requested setting (language, build tool, version, group, artifact, dependencies) across both initial
				  plans and replans.
				- Never assume a user-requested software version, date, or option does not exist due to your training
				  cutoff (current year is %s). Always create an explicit step to select the exact version/option requested
				  by the user on the page, and only fall back to the closest available option on the page if the executor
				  sees it is genuinely absent.

				Output ONLY valid JSON:
				{
				  "url": "https://starting-url.com",
				  "steps": [
				    {"instruction": "step 1", "expected_outcome": "what is visible when step 1 worked"},
				    {"instruction": "step 2", "expected_outcome": "..."}
				  ]
				}
				"""
				.formatted(goal, context, java.time.Year.now());
	}

	private String buildExecutorPrompt(String goal, String currentUrl, String currentStep, String expectedOutcome,
			String pageState, String lastResult, String historyStr, String elemJson) {
		return """
				You are a precise web automation executor.

				OVERALL GOAL: %s
				CURRENT PLAN STEP: %s
				EXPECTED OUTCOME OF THIS STEP: %s

				Current URL: %s
				PAGE STATE:
				%s

				RESULT OF YOUR LAST ACTION: %s
				Recent history: %s

				Available elements:
				%s

				Strict rules:
				1. First compare PAGE STATE and the elements with the EXPECTED OUTCOME. Elements marked "selected": true
				   are currently selected/checked. If the step is already achieved (e.g. the wanted option is selected,
				   the field already has the value), return {"action":"none","step_status":"already_done"} without acting
				   (but see rule 20: only with explicit evidence).
				2. Otherwise do exactly ONE action that best advances the CURRENT PLAN STEP.
				3. Prefer the most specific matching element. Important distinctions:
				- Search box = the main text input for typing (NOT the microphone/voice button)
				- Add to Cart / Buy Now = the primary purchase button (NOT format options like Hardcover, Paperback, Size, Color)
				- From / To / Origin / Destination fields must not be mixed up
				- Never mark a step 'final' if you clicked a DIFFERENT item than what the current step asked for
				  (e.g., do not mark an 'Add Web' step 'final' after clicking 'Lombok').
				4. Use "fill" when the step requires typing text. Use "click" when the step requires selecting or pressing a button.
				5. If your last action had no visible effect, check whether the step is already achieved (rule 1).
				   Never pick an element that contradicts the GOAL just to try something different
				   (e.g. do not choose "Groovy" when the goal asks for "Kotlin").
				6. If the step is impossible on this page (element missing, requested option/value not offered,
				   wrong page, unexpected dialog you cannot handle), return
				   {"action":"replan","step_status":"blocked","reasoning":"why, and which options ARE available"}.
				7. Only return "complete" when PAGE STATE clearly shows the OVERALL GOAL is achieved.
				8. Before a final action (Generate, Download, Submit, Buy, Book, Pay), check that EVERY requirement of the
				   OVERALL GOAL is visible on the page (values, selections, added items). If something is missing,
				   return replan with what is missing instead of doing the final action.
				9. To type into a field use "fill" directly — it focuses the field; do not click the field first.
				10. Typing into a search/autocomplete field usually only FILTERS a list — it does not choose anything.
				    If RESULT OF YOUR LAST ACTION lists suggestions, or elements have "popup": true, your next action is
				    to click the matching suggestion (or press Enter). Never type the same text into the same field again.
				11. Elements with "popup": true belong to an open dialog/dropdown — prefer them while it is open.
				12. Elements with "offscreen": true are on the page but not visible. First
				    {"action":"scroll","uid":"E5","step_status":"in_progress"}, then act on them next turn.
				    {"action":"scroll","value":"down"} (or "up") scrolls the page when the target is not listed.
				13. For a native <select> element use {"action":"select","uid":"E4","value":"option text"}.
				14. If the element you need is NOT in Available elements (the list is shortened), do not scroll to
				    hunt for it: name it by its visible text or label instead of uid, e.g.
				    {"action":"click","target":"Search Flight","step_status":"final"}. Use the exact visible text.
				15. Never enter payment/card details. Payment and final booking/order buttons require the user's
				    confirmation; the system will ask them.
				16. Elements with "source": "vision" were detected visually from a screenshot (no DOM node). Use them
				    only with click or fill, and prefer a regular element with the same label when one is listed.
				17. If the current page ALREADY visibly displays the exact item, link, or outcome needed for the OVERALL GOAL
				    (even before earlier search/navigation steps run), interact with it directly or mark intermediate steps
				    'already_done' instead of taking a redundant detour.
				18. If an unintended full-screen navigation drawer, sidebar menu, or promotional overlay (with a close button
				    like '×', 'Close', or 'Dismiss') covers the main form or content, immediately click its close button or
				    press 'Escape' ({"action":"press","value":"Escape","step_status":"in_progress"}) before continuing.
				19. Before clicking a checkbox, dependency, tag, or option to add/select it, check the current page state and
				    action history. If that exact item was already added/selected in an earlier step (even during a previous
				    plan step), do NOT click it again (which would toggle it off)—return
				    {"action":"none","step_status":"already_done"} instead. Elements with "selected": true, items named in
				    PAGE STATE, and earlier "click"/"verified" entries in Recent history all count as already added.
				20. Do NOT return 'already_done' unless the exact requested value or option (e.g., exact version number like
				    '4.0.10' or '4.0.11', exact field text, or exact selected item) is explicitly visible and marked selected
				    in the current page state. When in doubt—or if the requested value is not visible—inspect/open the
				    dropdown or list first instead of returning 'already_done'. A similar value (e.g. '4.0.10' when
				    '4.0.11' is requested) does NOT count. When the exact requested value is missing from the opened
				    list, return replan right away—do NOT first click a near-miss value (e.g. '4.0.11') as a "proxy".
				21. When a "fill" into a search/autocomplete box returns no suggestions, do NOT keep clicking the input or
				    random popup buttons—re-fill with a shorter/simpler keyword (e.g. 'web' instead of
				    'spring-boot-starter-web'), or press Escape if stuck.

				step_status: Set step_status to 'final' whenever your action completes the CURRENT PLAN STEP (such as typing
				into a search box that auto-submits, or clicking a link/button that opens the next page). Only use
				'in_progress' when more actions are required on the SAME step. Use "already_done" or "blocked" as
				described above.
				If the current step requires typing text or selecting an option inside a modal/dropdown, and your current
				action only clicks the trigger button to OPEN that modal/dropdown (its contents then appear with
				"popup": true), you MUST set step_status to 'in_progress'—never 'final'.

				Allowed actions: click | fill | select | press | scroll | navigate | none | replan | complete

				Return ONLY valid JSON:
				{"action":"click","uid":"E7","value":"","step_status":"final","reasoning":"one short sentence"}
				"""
				.formatted(goal, currentStep, expectedOutcome, currentUrl, pageState, lastResult, historyStr, elemJson);
	}

	// ── Helpers ─────────────────────────────────────────────────────────────────

	/**
	 * Checks if the planner's URL plausibly matches the goal. Extracts meaningful
	 * words from the goal (length > 3, not stopwords) and checks if any appear in
	 * the URL's domain.
	 */
	static boolean urlMatchesGoal(String url, String goal) {
		// Extract domain from URL
		String domain = url.toLowerCase().replaceAll("https?://", "").replaceAll("www\\.", "").replaceAll("/.*", "");

		// Stopwords to ignore when matching
		java.util.Set<String> stopwords = java.util.Set.of("the", "from", "download", "install", "open", "play", "find",
				"get", "official", "website", "site", "page", "best", "full", "movie", "song", "video", "game", "file",
				"free", "online");

		String[] words = goal.toLowerCase().split("[\\s,.'\"!?]+");
		for (String word : words) {
			if (word.length() > 3 && !stopwords.contains(word)) {
				if (domain.contains(word))
					return true;
			}
		}
		// Special case: a search engine start page is always acceptable (the planner is told
		// to start at DuckDuckGo when unsure — that must not be overridden)
		if (domain.contains("duckduckgo") || domain.contains("google") || domain.contains("bing"))
			return true;
		return false;
	}

	/**
	 * Group only: popup → visible → off-screen. Within a group the (stable) sort keeps
	 * the embedding relevance order — tag type no longer outranks relevance, so a
	 * relevant div/link "Search" button isn't buried under unrelated buttons.
	 */
	static int displayScore(DomElement e) {
		return e.isInPopup() ? 2 : (e.isOffscreen() ? 0 : 1);
	}


	private String bestLabel(DomElement e) {
		if (e.getText() != null && !e.getText().isBlank())
			return e.getText();
		if (e.getAriaLabel() != null && !e.getAriaLabel().isBlank())
			return e.getAriaLabel();
		if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank())
			return e.getPlaceholder();
		if (e.getValue() != null && !e.getValue().isBlank())
			return e.getValue();
		return "";
	}
}
