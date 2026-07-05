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

    public AgentAction getNextAction(String goal, String currentUrl, List<DomElement> elements, List<String> executionHistory) {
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
                    
                    Return ONLY one valid JSON object. No markdown. No explanation. No code fences. No comments.
                    {"action":"navigate","uid":"","value":"https://..."}
                    """.formatted(goal);
            } else {
                promptText = """
                    You are a universal web automation agent.
                    
                    GOAL: "%s"
                    
                    CURRENT STATE:
                    - URL: %s
                    - Progress so far: %s
                    
                    AVAILABLE ELEMENTS (%d elements, visible and interactive):
                    %s
                    
                    CRITICAL RULES:
                    1. Pick ONE action: click | fill | press | navigate | complete
                    2. click -> click the element (prefer elements with href for navigation)
                    3. fill -> type text in "value" attribute
                    4. press -> press a key (Enter, Escape, Tab, etc.) specified in "value"
                    5. navigate -> put URL in "value", leave "uid" blank
                    6. complete -> ONLY when ALL goal steps are done. FORBIDDEN if elements are still visible or goals remain.
                    7. NEVER repeat actions already in "Progress so far".
                    8. If a cookie banner or popup overlay is visible, dismiss it first.
                    9. If a search box is visible, USE IT (fill text, then follow up with press "Enter" if needed).
                    
                    Return ONLY one valid JSON object. No markdown. No explanation. No code fences. No comments.
                    {"action":"click","uid":"target-element-uid","value":""}
                    """.formatted(goal, currentUrl, historySummary, elements.size(), elemJson);
            }

            // Updated JSON template payload to dynamically accept the injected model string configuration name
            
            Map<String,Object> message = new HashMap<>();
            message.put("role","user");
            message.put("content", promptText);
            
            Map<String,Object> requestBodyMap = new HashMap<>();
            requestBodyMap.put("model", llmModel);
            requestBodyMap.put("response_format", Map.of("type", "json_object"));
            requestBodyMap.put("messages", List.of(message));
            
            String requestBody = mapper.writeValueAsString(requestBodyMap); 
//			TO CONVERT THE ABOVE JSON INTO INTERNET READABLE 
//          Networks (HTTP) don't understand Java objects or Java HashMaps. 
//          They can only transport bytes and text (strings) over the wire.
            
            HttpRequest request = HttpRequest.newBuilder()
            		.uri(URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    //Tells the receiving server: "Hey, the data I am sending you is formatted as JSON text."
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            System.out.println("RESPONSE STATUS: " + response.statusCode());
            System.out.println("RESPONSE BODY: " + response.body());
            
            if (response.statusCode() != 200) {
                throw new RuntimeException("LLM API Call failed with status code: " + response.statusCode());
            }

            var rootNode = mapper.readTree(response.body());
            String choiceJsonText = rootNode.path("choices").get(0).path("message").path("content").asText();

            return mapper.readValue(choiceJsonText, AgentAction.class);
//          Takes that clean, isolated string and maps its internal keys (action, uid, value)

        } catch (Exception e) {
        	e.printStackTrace();
            throw new RuntimeException("Failed to get action from LLM Client", e);
        }
    }

    private String escapeJson(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
    }
}