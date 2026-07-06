package com.web_auto.self_test.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;

/**
 * LlmClient v3 — two key improvements:
 *
 * 1. SHORT ID MAP: The LLM never sees UUIDs. Every snapshot builds a fresh
 *    E1/E2/E3... → real UUID map. The LLM returns "E3", we swap the real
 *    UUID back before Playwright touches it. This eliminates UUID hallucination.
 *
 * 2. PLANNER + EXECUTOR split: On the first call (bootstrap), the LLM produces
 *    both a starting URL AND a step-by-step plan. Every subsequent call is the
 *    executor: given the current plan step, pick one browser action. This keeps
 *    the model focused — it doesn't have to simultaneously plan and execute.
 */
@Service
public class LlmClient {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Value("${API_URL}")
    private String apiUrl;

    @Value("${API_KEY}")
    private String apiKey;

    @Value("${LLM_MODEL}")
    private String llmModel;

    // Short-ID → real UUID for current snapshot. Rebuilt every call.
    private final Map<String, String> shortIdToUid = new HashMap<>();

    // Plan produced by planner on step 1. Carried across all steps.
    private List<String> plan = new ArrayList<>();
    private int planStep = 0;

    public void resetPlan() {
        plan = new ArrayList<>();
        planStep = 0;
        shortIdToUid.clear();
    }

    public AgentAction getNextAction(String goal, String currentUrl,
                                     List<DomElement> elements,
                                     List<String> executionHistory) {
        try {
            boolean isBootstrap = currentUrl == null || currentUrl.isBlank()
                || currentUrl.equals("about:blank");

            // ── Build short-ID map for this snapshot ──────────────────────────
            shortIdToUid.clear();
            List<Map<String, Object>> compactElements = new ArrayList<>();

            // Rank: after a fill action, promote links/buttons over inputs
            boolean alreadyFilled = executionHistory.stream()
                .anyMatch(h -> h.startsWith("fill:"));

            List<DomElement> sorted = new ArrayList<>(elements);
            sorted.sort((a, b) ->
                Integer.compare(tagScore(b.getTag(), alreadyFilled),
                                tagScore(a.getTag(), alreadyFilled)));

            // Cap at 25 — small models lose focus above this
            List<DomElement> capped = sorted.size() > 25
                ? sorted.subList(0, 25) : sorted;

            for (int i = 0; i < capped.size(); i++) {
                DomElement e = capped.get(i);
                String shortId = "E" + (i + 1);
                shortIdToUid.put(shortId, e.getUid());

                String label = bestLabel(e);
                if (label.isBlank()) continue;

                Map<String, Object> compact = new LinkedHashMap<>();
                compact.put("id", shortId);
                compact.put("tag", e.getTag() != null ? e.getTag() : "");
                compact.put("label", label);
                if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank())
                    compact.put("placeholder", e.getPlaceholder());
                if (e.getHref() != null && !e.getHref().isBlank())
                    compact.put("href", e.getHref().length() > 70
                        ? e.getHref().substring(0, 70) + "..." : e.getHref());
                compactElements.add(compact);
            }

            String elemJson   = mapper.writeValueAsString(compactElements);
            String historyStr = executionHistory.isEmpty()
                ? "None" : String.join(" → ", executionHistory);

            String promptText;

            if (isBootstrap) {
                // ── PLANNER: produce URL + step plan ─────────────────────────
                promptText = buildPlannerPrompt(goal);
            } else {
                // ── EXECUTOR: pick one action for current plan step ───────────
                String currentStep = plan.isEmpty()
                    ? "Complete the goal: " + goal
                    : (planStep < plan.size() ? plan.get(planStep) : "Goal should be complete — return complete action");

                promptText = buildExecutorPrompt(
                    goal, currentUrl, currentStep, historyStr, elemJson);
            }

            String raw = callLlm(promptText);

            // Bootstrap: parse as planner response (has url + plan)
            if (isBootstrap) {
                var node = mapper.readTree(raw);
                String url = node.has("url") ? node.get("url").asText() : "";
                if (node.has("plan")) {
                    plan = new ArrayList<>();
                    for (var s : node.get("plan")) plan.add(s.asText());
                }

                // Sanity check: extract key nouns from goal and verify URL contains
                // at least one of them. If not, fall back to Google search.
                if (!urlMatchesGoal(url, goal)) {
                    System.out.println("⚠️  Planner URL '" + url
                        + "' doesn't match goal keywords — falling back to Google search.");
                    // Prepend a search step so the agent finds the right site
                    plan.add(0, "Fill the search box with '" + goal + "'");
                    plan.add(1, "Click the most relevant search result");
                    url = "https://www.google.com";
                }

                System.out.println("📋 Plan (" + plan.size() + " steps): " + plan);
                System.out.println("🌐 Starting URL: " + url);

                AgentAction navigate = new AgentAction();
                navigate.setAction("navigate");
                navigate.setUid("");
                navigate.setValue(url);
                return navigate;
            }

            // Executor: parse as action
            AgentAction action = mapper.readValue(raw, AgentAction.class);

            // Translate short ID → real UUID
            String shortId = action.getUid();
            if (shortId != null && shortId.matches("E\\d+")) {
                String realUid = shortIdToUid.get(shortId);
                if (realUid != null) {
                    System.out.println("🔑 " + shortId + " → " + realUid);
                    action.setUid(realUid);
                } else {
                    System.out.println("⚠️  Unknown id '" + shortId + "' — clearing");
                    action.setUid("");
                }
            }

            // Advance plan step when action succeeds (caller should call advancePlan)
            return action;

        } catch (Exception e) {
            System.err.println("❌ LLM call failed: " + e.getMessage());
            throw new RuntimeException("LLM call failed", e);
        }
    }

    /** Call after a successful action to advance the plan. */
    public void advancePlanStep() {
        if (planStep < plan.size() - 1) planStep++;
    }

    public String getCurrentPlanStep() {
        if (plan.isEmpty()) return "No plan";
        if (planStep >= plan.size()) return "Plan complete";
        return "Step " + (planStep + 1) + "/" + plan.size() + ": " + plan.get(planStep);
    }

    // ── HTTP ────────────────────────────────────────────────────────────────────

    private String callLlm(String prompt) throws Exception {
        Map<String, Object> message = new HashMap<>();
        message.put("role", "user");
        message.put("content", prompt);

        Map<String, Object> body = new HashMap<>();
        body.put("model", llmModel);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(message));

        String bodyJson = mapper.writeValueAsString(body);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(apiUrl))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
            .build();

        HttpResponse<String> response = httpClient.send(
            request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200)
            throw new RuntimeException("LLM API error " + response.statusCode()
                + ": " + response.body());

        var root = mapper.readTree(response.body());
        String raw = root.path("choices").get(0).path("message").path("content").asText().trim();

        // Strip markdown fences if present
        if (raw.startsWith("```json")) raw = raw.substring(7);
        else if (raw.startsWith("```")) raw = raw.substring(3);
        if (raw.endsWith("```")) raw = raw.substring(0, raw.length() - 3);

        System.out.println("🤖 LLM Response: " + raw.trim());
        return raw.trim();
    }

    // ── Prompts ─────────────────────────────────────────────────────────────────

    private String buildPlannerPrompt(String goal) {
        return """
            You are a web automation planner.

            GOAL: "%s"

            Your job:
            1. Identify the EXACT starting URL for this goal.
            2. Break the goal into ordered, atomic browser steps.

            CRITICAL URL RULES:
            - If the goal mentions a specific product or site by name (e.g. "tlauncher",
              "spring initializr", "riot games"), use THAT site's official URL directly.
            - Do NOT go to a related site (e.g. goal says "tlauncher" → use tlauncher.org,
              NOT minecraft.net or any other site).
            - If you are unsure of the exact URL, use a search engine:
              {"url": "https://www.google.com", "plan": ["Fill search with 'tlauncher official download site'", ...]}

            STEP RULES:
            - Each step = one real browser action (fill a field, click a button, download)
            - Steps must be doable by clicking or typing — no fake steps like "fill a URL"
            - Max 6 steps
            - Last step should be "Click the download/generate/submit button" or "complete"

            Return ONLY valid JSON, no markdown:
            {
              "url": "https://tlauncher.org",
              "plan": [
                "Click the Download button on the homepage",
                "Click the main installer download link"
              ]
            }
            """.formatted(goal);
    }

    private String buildExecutorPrompt(String goal, String currentUrl,
                                        String currentStep, String historyStr,
                                        String elemJson) {
        return """
            You are a web automation executor.

            OVERALL GOAL: "%s"
            CURRENT STEP TO EXECUTE: "%s"

            BROWSER STATE:
            - URL: %s
            - What happened so far: %s

            AVAILABLE ELEMENTS (use these exact ids):
            %s

            HOW TO DECIDE:
            - Look at CURRENT STEP — execute exactly that one step
            - If current step says "fill search" → find an input and fill it
            - If current step says "click result" → find and click the best matching link
            - If current step says "download" → find the download button/link
            - If the current step is already done (check history) → return complete

            RULES:
            1. ONE action: click | fill | press | navigate | complete
            2. Put the element "id" (like "E3") in the "uid" field — COPY EXACTLY
            3. NEVER repeat an action already in history
            4. complete → current step is fully done

            Return ONLY valid JSON, no markdown:
            {"action":"click","uid":"E5","value":""}
            """.formatted(goal, currentStep, currentUrl, historyStr, elemJson);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────

    /**
     * Checks if the planner's URL plausibly matches the goal.
     * Extracts meaningful words from the goal (length > 3, not stopwords)
     * and checks if any appear in the URL's domain.
     */
    private boolean urlMatchesGoal(String url, String goal) {
        if (url == null || url.isBlank()) return false;
        // Extract domain from URL
        String domain = url.toLowerCase()
            .replaceAll("https?://", "")
            .replaceAll("www\\.", "")
            .replaceAll("/.*", "");

        // Stopwords to ignore when matching
        java.util.Set<String> stopwords = java.util.Set.of(
            "the", "from", "download", "install", "open", "play", "find",
            "get", "official", "website", "site", "page", "best", "full",
            "movie", "song", "video", "game", "file", "free", "online"
        );

        String[] words = goal.toLowerCase().split("[\\s,.'\"!?]+");
        for (String word : words) {
            if (word.length() > 3 && !stopwords.contains(word)) {
                if (domain.contains(word)) return true;
            }
        }
        // Special case: Google/Bing search is always acceptable as fallback
        if (domain.contains("google") || domain.contains("bing")) return true;
        return false;
    }

    private int tagScore(String tag, boolean alreadyFilled) {
        if (tag == null) return 0;
        return switch (tag.toLowerCase()) {
            case "input", "textarea" -> alreadyFilled ? 20 : 100;
            case "button"            -> alreadyFilled ? 90 : 80;
            case "a"                 -> alreadyFilled ? 85 : 50;
            case "select"            -> 60;
            default                  -> 10;
        };
    }

    private String bestLabel(DomElement e) {
        if (e.getText()        != null && !e.getText().isBlank())        return e.getText();
        if (e.getAriaLabel()   != null && !e.getAriaLabel().isBlank())   return e.getAriaLabel();
        if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank()) return e.getPlaceholder();
        if (e.getValue()       != null && !e.getValue().isBlank())       return e.getValue();
        return "";
    }
}