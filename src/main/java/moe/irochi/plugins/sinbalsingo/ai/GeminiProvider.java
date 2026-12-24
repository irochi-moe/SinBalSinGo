package moe.irochi.plugins.sinbalsingo.ai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public record GeminiProvider(HttpClient http, String apiKey, String model, int maxTokens,
                             int timeoutSeconds, String thinkingLevel, boolean safetyBlockNone)
        implements AiProvider {

    private static final JsonObject BASE = JsonParser.parseString("""
            {
              "generationConfig": {
                "responseMimeType": "application/json"
              },
              "safetySettings": [
                {"category": "HARM_CATEGORY_HARASSMENT", "threshold": "BLOCK_NONE"},
                {"category": "HARM_CATEGORY_HATE_SPEECH", "threshold": "BLOCK_NONE"},
                {"category": "HARM_CATEGORY_SEXUALLY_EXPLICIT", "threshold": "BLOCK_NONE"},
                {"category": "HARM_CATEGORY_DANGEROUS_CONTENT", "threshold": "BLOCK_NONE"}
              ]
            }""").getAsJsonObject();

    @Override
    public String name() {
        return "GEMINI";
    }

    @Override
    public CompletableFuture<String> requestJudgement(String systemPrompt, String userContent) {
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
        return AiProvider.post(http, url, timeoutSeconds, buildBody(systemPrompt, userContent), "x-goog-api-key", apiKey)
                .thenApply(GeminiProvider::extractText);
    }

    String buildBody(String systemPrompt, String userContent) {
        Gson gson = new Gson();
        JsonObject body = BASE.deepCopy();
        JsonObject generation = body.getAsJsonObject("generationConfig");
        generation.add("responseJsonSchema", Policy.schema());
        generation.addProperty("maxOutputTokens", maxTokens);
        if (!thinkingLevel.isBlank()) generation.add("thinkingConfig", gson.toJsonTree(Map.of("thinkingLevel", thinkingLevel)));
        if (!safetyBlockNone) body.remove("safetySettings");

        body.add("system_instruction", gson.toJsonTree(Map.of("parts", List.of(Map.of("text", systemPrompt)))));
        body.add("contents", gson.toJsonTree(List.of(
                Map.of("role", "user", "parts", List.of(Map.of("text", userContent))))));
        return body.toString();
    }

    static String extractText(String body) {
        JsonArray candidates = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("candidates");
        if (candidates == null || candidates.isEmpty()) throw new IllegalStateException("No candidates");

        JsonObject candidate = candidates.get(0).getAsJsonObject();
        if (!new JsonPrimitive("STOP").equals(candidate.get("finishReason"))) throw new IllegalStateException("Incomplete");
        JsonObject content = candidate.getAsJsonObject("content");
        JsonArray parts = content != null ? content.getAsJsonArray("parts") : null;
        if (parts != null) {
            for (JsonElement element : parts) {
                JsonObject part = element.getAsJsonObject();
                boolean thought = part.has("thought") && part.get("thought").getAsBoolean();
                if (!thought && part.has("text")) return part.get("text").getAsString();
            }
        }
        throw new IllegalStateException("No text");
    }
}
