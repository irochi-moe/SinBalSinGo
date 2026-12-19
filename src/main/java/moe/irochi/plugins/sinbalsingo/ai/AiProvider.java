package moe.irochi.plugins.sinbalsingo.ai;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public interface AiProvider {

    String name();

    String model();

    String apiKey();

    default boolean isConfigured() {
        return !apiKey().isBlank();
    }

    CompletableFuture<String> requestJudgement(String systemPrompt, String userContent);

    /** Any status but 200 fails without the body, which may hold secrets. */
    static CompletableFuture<String> post(HttpClient http, String url, int timeoutSeconds, String body, String... headers) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("content-type", "application/json")
                .headers(headers)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        // The request timeout ends once the headers arrive; a body that then stalls would leave its case waiting forever.
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
            return response.body();
        }).orTimeout(timeoutSeconds + 10L, TimeUnit.SECONDS);
    }
}
