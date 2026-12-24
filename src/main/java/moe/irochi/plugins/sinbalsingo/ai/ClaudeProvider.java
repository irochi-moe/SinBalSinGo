package moe.irochi.plugins.sinbalsingo.ai;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public record ClaudeProvider(HttpClient http, String apiKey, String model,
                             int maxTokens, int timeoutSeconds, String effort) implements AiProvider {

    @Override
    public String name() {
        return "CLAUDE";
    }

    @Override
    public CompletableFuture<String> requestJudgement(String systemPrompt, String userContent) {
        return AiProvider.post(http, "https://api.anthropic.com/v1/messages", timeoutSeconds,
                buildBody(systemPrompt, userContent), "x-api-key", apiKey, "anthropic-version", "2026-10-21")
                .thenApply(ClaudeProvider::extractText);
    }

    String buildBody(String systemPrompt, String userContent) {
        JsonObject format = new JsonObject();
        format.addProperty("type", "json_schema");
        format.add("schema", schema());
        JsonObject output = new JsonObject();
        output.add("format", format);
        if (!effort.isBlank()) output.addProperty("effort", effort);

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", maxTokens);
        body.addProperty("system", systemPrompt);
        body.add("messages", new Gson().toJsonTree(List.of(Map.of("role", "user", "content", userContent))));
        body.add("output_config", output);
        return body.toString();
    }

    /** Claude rejects numeric bounds with a 400; Assessment.parse still enforces them on the answer. */
    private static JsonObject schema() {
        JsonObject schema = Policy.schema();
        JsonObject finding = schema.getAsJsonObject("properties").getAsJsonObject("findings")
                .getAsJsonObject("items").getAsJsonObject("properties");
        for (String score : List.of("severity", "confidence")) {
            finding.getAsJsonObject(score).remove("minimum");
            finding.getAsJsonObject(score).remove("maximum");
        }
        return schema;
    }

    static String extractText(String body) {
        JsonObject response = JsonParser.parseString(body).getAsJsonObject();
        // A refusal, a token limit or a schema failure also arrives as HTTP 200.
        if (!new JsonPrimitive("end_turn").equals(response.get("stop_reason"))) throw new IllegalStateException("Incomplete");

        String text = null;
        for (JsonElement element : response.getAsJsonArray("content")) {
            JsonObject block = element.getAsJsonObject();
            if ("text".equals(block.get("type").getAsString())) text = block.get("text").getAsString();
        }
        if (text == null) throw new IllegalStateException("No text");
        return text;
    }
}
