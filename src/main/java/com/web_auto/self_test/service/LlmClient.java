package com.web_auto.self_test.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;

@Service
public class LlmClient {

	private final ObjectMapper mapper = new ObjectMapper();
	private final HttpClient httpClient = HttpClient.newHttpClient();

	// REMOVED static keyword so Spring Boot can correctly inject values
	@Value("${API_URL}")
	private String apiUrl;

	@Value("${API_KEY}")
	private String apiKey;

	@Value("${LLM_MODEL}") // Defaults to gpt-4o if not specified in properties
	private String llmModel;

	public AgentAction getNextAction(String goal, String currentUrl, List<DomElement> elements,
			List<String> executionHistory) {
		try {
			boolean isBootstrap = currentUrl == null || currentUrl.isBlank() || currentUrl.equals("about:blank");
			String promptText;

			String elemJson = mapper.writeValueAsString(elements);
			String historySummary = executionHistory.isEmpty() ? "None" : String.join(" -> ", executionHistory);

			if (isBootstrap) {
				promptText = """
				        You are a universal web automation agent.
				        
				        GOAL: "%s"
				        
				        No website is open yet. Identify the best starting URL.
				        IMPORTANT: Only use URLs you are certain about. If unsure, use the site's homepage and search from there.
				        Do NOT guess specific IDs, slugs, or app numbers in URLs.
				        
				        Return ONLY a compact JSON object on ONE line. No markdown, no explanation, no code fences, no comments, no newlines inside.
				        {"action":"navigate","uid":"","value":"https://..."}
				        """.formatted(goal);
			} else {
				promptText = """
						You are a universal web automation agent. You control a web browser via Playwright.

						GOAL: "%s"

						CURRENT STATE:
						- URL: %s
						- Progress so far: %s

						AVAILABLE ELEMENTS (top %d most relevant, short IDs like E1, E2):
						%s

						CRITICAL RULES — FOLLOW EXACTLY:
						1. Pick ONE action: click | fill | press | navigate | complete
						2. Use the EXACT uid from the list above. Do NOT invent UIDs.
						3. click -> click the element. Prefer video thumbnails, search results, or obvious next-step buttons.
						4. fill -> type text in the "value" field. Use the search box if you need to find something.
						5. press -> press a key (Enter, Escape, Tab, etc.). Use ONLY if no clickable element achieves the goal.
						6. navigate -> put URL in "value", leave "uid" blank. Use ONLY if completely stuck on wrong site.
						7. complete -> USE THIS when the goal is ACHIEVED. Examples:
						   - Goal was "play song" and a video/audio is now playing -> complete
						   - Goal was "search for X" and search results are showing -> complete
						   - Goal was "open site" and you're on that site -> complete
						   - Goal was "add to cart" and item is in cart -> complete
						   DO NOT keep browsing. DO NOT click "related videos" or suggestions.
						8. If a cookie banner or popup blocks interaction, dismiss it FIRST.
						9. If you already searched and results are visible, CLICK a result. Do NOT search again with slightly different text.
						10. If an action FAILED in "Progress so far", NEVER retry that same UID. Pick a different one.
						11. Be DECISIVE. Don't browse around. Take the shortest path to the goal.
						12. SEARCH FIRST RULE: If the current page does NOT clearly show content matching the goal 
						(e.g., goal is "CR7" but page shows unrelated videos), use fill on the search box with the goal keywords,
						then press Enter. Do NOT click random trending videos.
						
						Return ONLY a compact JSON object on ONE line. No markdown, no explanation, no code fences, no comments, no newlines inside.
						Example: {"action":"click","uid":"E12","value":""}
						"""
						.formatted(goal, currentUrl, historySummary, elements.size(), elemJson);
			}

			// Updated JSON template payload to dynamically accept the injected model string
			// configuration name

			Map<String, Object> message = new HashMap<>();
			message.put("role", "user");
			message.put("content", promptText);

			Map<String, Object> requestBodyMap = new HashMap<>();
			requestBodyMap.put("model", llmModel);
			requestBodyMap.put("response_format", Map.of("type", "json_object"));
			requestBodyMap.put("messages", List.of(message));

			String requestBody = mapper.writeValueAsString(requestBodyMap);
//			TO CONVERT THE ABOVE JSON INTO INTERNET READABLE 
//          Networks (HTTP) don't understand Java objects or Java HashMaps. 
//          They can only transport bytes and text (strings) over the wire.

			HttpRequest request = HttpRequest.newBuilder().uri(URI.create(apiUrl))
					.header("Content-Type", "application/json")
					// Tells the receiving server: "Hey, the data I am sending you is formatted as
					// JSON text."
					.header("Authorization", "Bearer " + apiKey).POST(HttpRequest.BodyPublishers.ofString(requestBody))
					.build();

			HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

			System.out.println("RESPONSE STATUS: " + response.statusCode());
			System.out.println("RESPONSE BODY: " + response.body());

			if (response.statusCode() != 200) {
				throw new RuntimeException("LLM API Call failed with status code: " + response.statusCode());
			}

			var rootNode = mapper.readTree(response.body());
			String choiceJsonText = rootNode.path("choices").get(0).path("message").path("content").asText();

			choiceJsonText = choiceJsonText
				    .replaceAll("(?m)^\\s+", "")      // strip leading whitespace per line
				    .replaceAll("\\n|\\r", "")        // remove newlines
				    .replaceAll("\\s*\"\\s+", "\"")   // fix " uid" -> "uid"
				    .trim();

				return mapper.readValue(choiceJsonText, AgentAction.class);
		
//          Takes that clean, isolated string and maps its internal keys (action, uid, value)

		} catch (Exception e) {
			e.printStackTrace();
			throw new RuntimeException("Failed to get action from LLM Client", e);
		}
	}

	private String escapeJson(String input) {
		if (input == null)
			return "";
		return input.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t",
				"\\t");
	}
}