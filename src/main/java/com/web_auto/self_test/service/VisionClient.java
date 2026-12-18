package com.web_auto.self_test.service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.self_test.model.DomElement;

/**
 * Client for the local Cactus Mirage vision server. Sends a viewport screenshot
 * and turns the detected elements into {@link DomElement}s (source = "mirage")
 * with viewport-pixel centers, so the executor can act on things the DOM
 * snapshot cannot see (canvas widgets, image-only buttons, ...).
 *
 * Never throws: if the server is offline or errors, the agent runs DOM-only.
 */
@Service
public class VisionClient {

    /** Short connect timeout: an offline server still fails fast (DOM-only mode). */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();

    /** Whole-request timeout: local inference can be slow on a cold/first request. */
    @Value("${aether.vision.timeout-seconds:15}")
    private int timeoutSeconds = 15;

    @Value("${aether.vision.url:http://localhost:8001/vision/parse}")
    private String visionUrl;

    @Value("${aether.vision.enabled:true}")
    private boolean enabled;

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * @param screenshot     PNG bytes of the current viewport
     * @param viewportWidth  viewport width in CSS pixels
     * @param viewportHeight viewport height in CSS pixels
     * @return vision-detected elements, or an empty list if disabled/unavailable
     */
    public List<DomElement> detectElements(byte[] screenshot, int viewportWidth, int viewportHeight) {
        if (!enabled || screenshot == null || screenshot.length == 0) return List.of();
        try {
            String boundary = "----AetherBoundary" + UUID.randomUUID().toString().replace("-", "");
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(visionUrl))
                .timeout(Duration.ofSeconds(Math.max(1, timeoutSeconds)))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody(boundary, screenshot)))
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                warn("HTTP " + response.statusCode());
                return List.of();
            }
            return parseElements(mapper.readTree(response.body()), viewportWidth, viewportHeight);
        } catch (Exception e) {
            warn(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            return List.of();
        }
    }

    /**
     * Parses {"elements":[{"label","type","bbox":[x1,y1,x2,y2]}]} (bbox normalised
     * to 0–1000) into elements centered in viewport pixels. Malformed entries are skipped.
     */
    static List<DomElement> parseElements(JsonNode root, int viewportWidth, int viewportHeight) {
        List<DomElement> out = new ArrayList<>();
        JsonNode arr = root == null ? null : root.get("elements");
        if (arr == null || !arr.isArray()) return out;

        for (JsonNode n : arr) {
            String label = n.path("label").asText("").trim();
            JsonNode bbox = n.get("bbox");
            if (label.isEmpty() || bbox == null || !bbox.isArray() || bbox.size() != 4) continue;
            boolean numeric = true;
            for (JsonNode c : bbox) numeric &= c.isNumber();
            if (!numeric) continue;

            double x1 = bbox.get(0).asDouble(), y1 = bbox.get(1).asDouble();
            double x2 = bbox.get(2).asDouble(), y2 = bbox.get(3).asDouble();

            DomElement e = new DomElement();
            e.setUid("vision-" + UUID.randomUUID());
            e.setTag("vision");
            e.setType(n.path("type").asText(""));
            e.setText(label.length() > 80 ? label.substring(0, 80) + "..." : label);
            e.setCenterX(((x1 + x2) / 2000.0) * viewportWidth);
            e.setCenterY(((y1 + y2) / 2000.0) * viewportHeight);
            e.setSource("mirage");
            e.setEnabled(true);
            out.add(e);
        }
        return out;
    }

    private static byte[] multipartBody(String boundary, byte[] png) {
        ByteArrayOutputStream body = new ByteArrayOutputStream(png.length + 256);
        String head = "--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"file\"; filename=\"screenshot.png\"\r\n"
            + "Content-Type: image/png\r\n\r\n";
        body.writeBytes(head.getBytes(StandardCharsets.UTF_8));
        body.writeBytes(png);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return body.toByteArray();
    }

    private void warn(String reason) {
        System.out.println("⚠️  Mirage vision unavailable (" + reason + ") — DOM-only mode");
    }
}
