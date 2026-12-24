package moe.irochi.plugins.sinbalsingo.ai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public record OpenAiProvider(HttpClient http, String apiKey, String model,
                             int maxTokens, int timeoutSeconds, String reasoningEffort) implements AiProvider {

    private static final JsonObject BASE = JsonParser.parseString("""
            {
              "response_format": {
                "type": "json_schema",
                "json_schema": {"name": "moderation_assessment", "strict": true}
              }
            }""").getAsJsonObject();

    @Override
    public String name() {
        return "OPENAI";
    }

    @Override
    public CompletableFuture<String> requestJudgement(String systemPrompt, String userContent) {
        return AiProvider.post(http, "https://api.openai.com/v1/chat/completions", timeoutSeconds,
                buildBody(systemPrompt, userContent), "authorization", "Bearer " + apiKey)
                .thenApply(OpenAiProvider::extractText);
    }

    String buildBody(String systemPrompt, String userContent) {
        JsonObject body = BASE.deepCopy();
        body.getAsJsonObject("response_format").getAsJsonObject("json_schema").add("schema", Policy.schema());
        body.addProperty("model", model);
        if (!reasoningEffort.isBlank()) body.addProperty("reasoning_effort", reasoningEffort);
        body.addProperty("max_completion_tokens", maxTokens);
        body.add("messages", new Gson().toJsonTree(List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userContent))));
        return body.toString();
    }

    static String extractText(String body) {
        JsonArray choices = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) throw new IllegalStateException("No choices");

        JsonObject choice = choices.get(0).getAsJsonObject();
        if (!new JsonPrimitive("stop").equals(choice.get("finish_reason"))) throw new IllegalStateException("Incomplete");
        JsonObject message = choice.getAsJsonObject("message");
        if (message.has("refusal") && !message.get("refusal").isJsonNull()) throw new IllegalStateException("Refused");
        if (!message.has("content") || message.get("content").isJsonNull()) throw new IllegalStateException("No content");
        return message.get("content").getAsString();
    }
}
