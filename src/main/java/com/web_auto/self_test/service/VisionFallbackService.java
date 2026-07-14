package com.web_auto.self_test.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.web_auto.self_test.model.AgentAction;

/**
 * Vision fallback — only called when the DOM-based agent is stuck.
 * Takes a screenshot and asks a vision-capable model what to do next.
 *
 * Uses a SEPARATE model from the main executor (qwen3-vl-8b-instruct)
 * so vision calls don't inflate your main token cost.
 *
 * Triggered by ExecutionLoopService when:
 *  - Same URL for 3+ consecutive steps with no progress
 *  - fill + custom dropdown fallback both failed
 *  - click succeeded but page didn't change after 2 attempts
 */
@Service
public class VisionFallbackService {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient   httpClient = HttpClient.newHttpClient();

    @Value("${API_URL}")
    private String apiUrl;

    @Value("${API_KEY}")
    private String apiKey;

    // Separate cheap vision model — don't use the main model for this
    @Value("${VISION_MODEL}")
    private String VISION_MODEL;

    /**
     * Takes a screenshot of the current page and asks the vision model
     * what single action to take to make progress toward the goal.
     *
     * Returns an AgentAction with either:
     *  - action=click, value=text description of what to click (not a UID)
     *  - action=navigate, value=URL if model suggests going somewhere else
     *  - action=complete if the goal appears to be already done
     */
    public AgentAction analyzeAndSuggest(Page page, String goal,
                                          String currentStep, String historyStr) {
        try {
            System.out.println("👁️  Vision fallback triggered — taking screenshot...");

            // Take full-page screenshot as base64
            byte[] screenshotBytes = page.screenshot(
                new Page.ScreenshotOptions().setFullPage(false)); // viewport only
            String base64Image = Base64.getEncoder().encodeToString(screenshotBytes);

            String prompt = """
                You are a web automation assistant analyzing a browser screenshot.

                OVERALL GOAL: "%s"
                CURRENT STEP: "%s"
                WHAT HAPPENED SO FAR: %s

                Look at the screenshot carefully.

                Tell me the single best next action to make progress toward the goal.
                Focus on visible buttons, links, and input fields.

                Rules:
                - If you see a button or link to click, return action=click and
                  describe its exact visible text in "value"
                - If you see an input field to fill, return action=fill,
                  describe the field in "uid_hint" and the text to type in "value"
                - If the goal is already achieved (video playing, file downloaded, etc.)
                  return action=complete
                - If the page is completely wrong, suggest a navigate action

                Return ONLY valid JSON:
                {"action":"click","uid_hint":"","value":"text of thing to click"}
                """.formatted(goal, currentStep, historyStr);

            // Build multimodal message with image
            Map<String, Object> imageContent = new HashMap<>();
            imageContent.put("type", "image_url");
            imageContent.put("image_url", Map.of(
                "url", "data:image/png;base64," + base64Image
            ));

            Map<String, Object> textContent = new HashMap<>();
            textContent.put("type", "text");
            textContent.put("text", prompt);

            Map<String, Object> message = new HashMap<>();
            message.put("role", "user");
            message.put("content", List.of(imageContent, textContent));

            Map<String, Object> body = new HashMap<>();
            body.put("model", VISION_MODEL);
            body.put("max_tokens", 200);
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

            if (response.statusCode() != 200) {
                System.out.println("⚠️  Vision API error " + response.statusCode()
                    + " — skipping vision fallback");
                return null;
            }

            var root = mapper.readTree(response.body());
            String raw = root.path("choices").get(0)
                .path("message").path("content").asText().trim();

            // Strip markdown
            if (raw.startsWith("```json")) raw = raw.substring(7);
            else if (raw.startsWith("```")) raw = raw.substring(3);
            if (raw.endsWith("```")) raw = raw.substring(0, raw.length() - 3);
            raw = raw.trim();

            System.out.println("👁️  Vision suggests: " + raw);

            var actionNode = mapper.readTree(raw);
            AgentAction action = new AgentAction();
            action.setAction(actionNode.path("action").asText("click"));
            action.setValue(actionNode.path("value").asText(""));

            // uid_hint is a text description — ExecutionLoopService will use
            // it to find the element by text match rather than by UID
            String uidHint = actionNode.path("uid_hint").asText("");
            action.setUid("VISION_HINT:" + uidHint);

            return action;

        } catch (Exception e) {
            System.out.println("⚠️  Vision fallback failed: " + e.getMessage().split("\n")[0]);
            return null; // caller handles null → continue with DOM approach
        }
    }
}