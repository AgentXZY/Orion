package com.web_auto.self_test.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;

/**
 * LLM Client - v2.0 Pro
 */
@Service
public class LlmClient {

    private final ObjectMapper mapper = new ObjectMapper();
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${API_URL}")
    private String apiUrl;

    @Value("${API_KEY}")
    private String apiKey;

    @Value("${LLM_MODEL}")
    private String llmModel;

    private Map<String, String> shortIdToUid = new HashMap<>();

    public AgentAction getNextAction(String goal, String currentUrl,
                                     List<DomElement> elements, String historyContext,
                                     List<String> completedGoals, List<String> remainingGoals) {
        return getNextAction(goal, currentUrl, elements, historyContext, 
                            completedGoals, remainingGoals, "");
    }

    public AgentAction getNextAction(String goal, String currentUrl,
                                     List<DomElement> elements, String historyContext,
                                     List<String> completedGoals, List<String> remainingGoals,
                                     String extraInstruction) {
        try {
            boolean isBootstrap = currentUrl == null || currentUrl.isBlank()
                || currentUrl.equals("about:blank");

            shortIdToUid = new LinkedHashMap<>();
            List<Map<String, String>> compactElements = new ArrayList<>();

            for (int i = 0; i < elements.size(); i++) {
                DomElement e = elements.get(i);
                String shortId = "E" + (i + 1);
                shortIdToUid.put(shortId, e.getUid());

                String label = bestLabel(e);
                if (label.isBlank()) continue;

                Map<String, String> compact = new LinkedHashMap<>();
                compact.put("id", shortId);
                compact.put("tag", e.getTag() != null ? e.getTag() : "");
                compact.put("label", label.length() > 60 ? label.substring(0, 60) + "..." : label);

                if (e.getType() != null && !e.getType().isBlank()) 
                    compact.put("type", e.getType());
                if (e.getRole() != null && !e.getRole().isBlank()) 
                    compact.put("role", e.getRole());
                if (e.getHref() != null && !e.getHref().isBlank()) {
                    String href = e.getHref().length() > 60 
                        ? e.getHref().substring(0, 60) + "..." : e.getHref();
                    compact.put("href", href);
                }
                compactElements.add(compact);
            }

            String elemJson = mapper.writeValueAsString(compactElements);

            String prompt = isBootstrap
                ? buildBootstrapPrompt(goal)
                : buildActionPrompt(goal, currentUrl, historyContext, elemJson, extraInstruction);

            System.out.println("\n--- PROMPT ---");
            System.out.println(prompt.length() > 800 ? prompt.substring(0, 800) + "... [truncated]" : prompt);
            System.out.println("---------------\n");

            String raw = callLlm(prompt);

            System.out.println("🤖 LLM Raw: " + raw);

            AgentAction action = mapper.readValue(raw, AgentAction.class);

            String shortId = action.getUid();
            if (shortId != null && shortId.matches("E\\d+")) {
                String realUid = shortIdToUid.get(shortId);
                if (realUid != null) {
                    System.out.println("🔑 Resolved " + shortId + " -> " + realUid);
                    action.setUid(realUid);
                } else {
                    System.out.println("⚠️  Unknown short ID '" + shortId + "' - clearing");
                    action.setUid("");
                }
            }

            return action;

        } catch (Exception e) {
            System.err.println("❌ LLM call failed: " + e.getMessage());
            throw new RuntimeException("Failed to get action from LLM", e);
        }
    }

    private String callLlm(String prompt) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("model", llmModel);
            body.put("temperature", 0.1);
            body.put("max_tokens", 150);
            body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(apiKey);
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

            System.out.println("📡 Calling LLM: " + apiUrl + " | Model: " + llmModel);
            long start = System.currentTimeMillis();

            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                apiUrl, HttpMethod.POST, entity,
                new ParameterizedTypeReference<Map<String, Object>>() {}
            );

            long elapsed = System.currentTimeMillis() - start;
            System.out.println("⚡ LLM latency: " + elapsed + "ms");

            Map<String, Object> resp = response.getBody();
            if (resp == null) throw new RuntimeException("Null response body");

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> choices = (List<Map<String, Object>>) resp.get("choices");
            if (choices == null || choices.isEmpty()) 
                throw new RuntimeException("No choices in response");

            @SuppressWarnings("unchecked")
            Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
            if (message == null) throw new RuntimeException("No message in choice");

            String raw = ((String) message.get("content")).trim();

            if (raw.startsWith("```json")) raw = raw.substring(7);
            else if (raw.startsWith("```")) raw = raw.substring(3);
            if (raw.endsWith("```")) raw = raw.substring(0, raw.length() - 3);

            return raw.trim();

        } catch (Exception e) {
            throw new RuntimeException("LLM API call failed: " + e.getMessage(), e);
        }
    }

    private String buildBootstrapPrompt(String goal) {
        return "You are AETHER, an elite web automation agent. You control a real browser.\n\n" +
            "GOAL: \"" + escapePrompt(goal) + "\"\n\n" +
            "No website is open yet. Your first action MUST be to navigate to the correct starting URL.\n\n" +
            "RULES:\n" +
            "- Only use URLs you are 100% certain about\n" +
            "- If unsure, go to the site's main page (e.g., https://www.youtube.com)\n" +
            "- NEVER guess specific video IDs, slugs, or paths\n" +
            "- NEVER hallucinate URLs\n\n" +
            "Return ONLY a valid JSON object. No markdown, no explanation, no comments.\n" +
            "{\"action\":\"navigate\",\"uid\":\"\",\"value\":\"https://...\"}";
    }

    private String buildActionPrompt(String goal, String currentUrl, String historyContext,
                                     String elemJson, String extraInstruction) {
        return "You are AETHER, an elite web automation agent controlling a real browser.\n\n" +
            "GOAL: \"" + escapePrompt(goal) + "\"\n\n" +
            "CURRENT STATE:\n" +
            "- URL: " + currentUrl + "\n" +
            (historyContext.isBlank() ? "- No previous actions\n" : historyContext) + "\n" +
            "AVAILABLE ELEMENTS (" + compactElementsCount(elemJson) + " interactive elements on page):\n" +
            elemJson + "\n\n" +
            (extraInstruction.isBlank() ? "" : "SPECIAL INSTRUCTION: " + extraInstruction + "\n\n") +
            "HOW TO THINK:\n" +
            "1. Analyze the page - what is the CURRENT state? (homepage, results page, video page, etc.)\n" +
            "2. Check your progress - what have you already done? What remains?\n" +
            "3. If a cookie banner or popup blocks interaction, DISMISS it first\n" +
            "4. If a search box is visible and you haven't searched yet -> FILL it with the search term\n" +
            "5. If search results are visible -> CLICK the most relevant result\n" +
            "6. If you're on a video page and it needs to play -> CLICK the play button\n" +
            "7. If the goal is fully achieved -> COMPLETE\n\n" +
            "STRICT RULES - VIOLATION = FAILURE:\n" +
            "1. ONE action only: click | fill | press | navigate | complete\n" +
            "2. Use the EXACT \"id\" field (e.g., \"E3\") in the \"uid\" field - copy it exactly\n" +
            "3. fill -> put text in \"value\", the system handles submission\n" +
            "4. click -> use for buttons, links, play buttons, etc.\n" +
            "5. press -> use for keys like \"Enter\", \"Escape\", \"Tab\" in \"value\"\n" +
            "6. navigate -> put full URL in \"value\", \"uid\" must be empty\n" +
            "7. complete -> ONLY when ALL sub-goals are done. FORBIDDEN if any goals remain.\n" +
            "8. NEVER repeat an action that is already in your history with no effect\n" +
            "9. If you already searched (check history), do NOT fill the search box again - click a result instead\n" +
            "10. If no relevant elements exist, use navigate to go to the right page\n" +
            "11. NEVER output markdown, explanations, or comments - ONLY raw JSON\n\n" +
            "Return ONLY valid JSON:\n" +
            "{\"action\":\"click\",\"uid\":\"E3\",\"value\":\"\"}";
    }

    private int compactElementsCount(String elemJson) {
        int count = 0;
        for (int i = 0; i < elemJson.length(); i++) {
            if (elemJson.charAt(i) == '{') count++;
        }
        return count;
    }

    private String bestLabel(DomElement e) {
        if (e.getText() != null && !e.getText().isBlank()) return e.getText().trim();
        if (e.getAriaLabel() != null && !e.getAriaLabel().isBlank()) return e.getAriaLabel().trim();
        if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank()) return e.getPlaceholder().trim();
        if (e.getValue() != null && !e.getValue().isBlank()) return e.getValue().trim();
        return "";
    }

    private String escapePrompt(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", " ")
                    .replace("\r", "");
    }
}