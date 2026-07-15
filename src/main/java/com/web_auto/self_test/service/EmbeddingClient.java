package com.web_auto.self_test.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class EmbeddingClient {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Value("${API_URL}")
    private String apiUrl;

    @Value("${API_KEY}")
    private String apiKey;

    @Value("${EMBEDDING_MODEL}")
    private String embeddingModel;

    public List<Integer> rankBySimilarity(String query, List<String> texts, int topK) {
        try {
            if (texts.isEmpty()) return List.of();

            float[] queryVec = embedSingle(query);
            List<float[]> textVecs = embedBatch(texts);

            List<ScoredIndex> scored = new ArrayList<>();
            for (int i = 0; i < textVecs.size(); i++) {
                double sim = cosineSimilarity(queryVec, textVecs.get(i));
                scored.add(new ScoredIndex(i, sim));
            }

            return scored.stream()
                .sorted((a, b) -> Double.compare(b.sim, a.sim))
                .limit(topK)
                .map(s -> s.index)
                .collect(Collectors.toList());

        } catch (Exception e) {
            System.err.println("Embedding ranking failed, falling back to original order: " + e.getMessage());
            e.printStackTrace();
            List<Integer> fallback = new ArrayList<>();
            for (int i = 0; i < Math.min(topK, texts.size()); i++) fallback.add(i);
            return fallback;
        }
    }

    private float[] embedSingle(String text) throws Exception {
        return embedBatch(List.of(text)).get(0);
    }

    private List<float[]> embedBatch(List<String> texts) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("model", embeddingModel);
        body.put("input", texts);

        String jsonBody = mapper.writeValueAsString(body);
        String embedUrl = apiUrl.replace("/chat/completions", "/embeddings");

        int maxRetries = 3;
        int delayMs = 1000;
        HttpResponse<String> response = null;
        Exception lastException = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(embedUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

                response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    break;
                } else {
                    System.err.println("⚠️ Embedding API attempt " + attempt + " returned status " + response.statusCode() + ": " + response.body());
                    if (attempt < maxRetries) {
                        Thread.sleep(delayMs * attempt);
                    }
                }
            } catch (Exception e) {
                System.err.println("⚠️ Embedding API attempt " + attempt + " failed: " + e.getMessage());
                lastException = e;
                if (attempt < maxRetries) {
                    Thread.sleep(delayMs * attempt);
                }
            }
        }

        if (response == null || response.statusCode() != 200) {
            if (lastException != null) {
                throw lastException;
            }
            throw new RuntimeException("Embedding API failed after " + maxRetries + " attempts: " + (response != null ? response.statusCode() + " body: " + response.body() : "unknown error"));
        }

        var root = mapper.readTree(response.body());
        var dataArray = root.get("data");

        List<float[]> vectors = new ArrayList<>();
        for (var item : dataArray) {
            var embeddingArr = item.get("embedding");
            float[] vec = new float[embeddingArr.size()];
            for (int i = 0; i < embeddingArr.size(); i++) {
                vec[i] = (float) embeddingArr.get(i).asDouble();
            }
            vectors.add(vec);
        }

        return vectors;
    }

    private double cosineSimilarity(float[] a, float[] b) {
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private record ScoredIndex(int index, double sim) {}
}