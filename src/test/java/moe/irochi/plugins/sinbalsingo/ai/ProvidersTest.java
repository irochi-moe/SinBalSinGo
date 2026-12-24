package moe.irochi.plugins.sinbalsingo.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProvidersTest {

    @Test
    void providersSendHighReasoningWithStructuredAssessments() {
        var openai = new OpenAiProvider(null, "unused", "gpt-6.2-sol", 8192, 60, "high");
        var o = JsonParser.parseString(openai.buildBody("policy", "evidence")).getAsJsonObject();
        assertEquals("gpt-6.2-sol", o.get("model").getAsString());
        assertEquals("high", o.get("reasoning_effort").getAsString());
        assertTrue(o.getAsJsonObject("response_format").getAsJsonObject("json_schema").get("strict").getAsBoolean());
        assertEquals(JsonParser.parseString("[{\"role\": \"system\", \"content\": \"policy\"}, {\"role\": \"user\", \"content\": \"evidence\"}]"),
                o.get("messages"));

        var g = generationConfig(new GeminiProvider(null, "unused", "gemini-helium", 8192, 60, "high", true));
        assertEquals("high", g.getAsJsonObject("thinkingConfig").get("thinkingLevel").getAsString());
        assertEquals(Policy.schema(), g.getAsJsonObject("responseJsonSchema"));
        var gemini = JsonParser.parseString(new GeminiProvider(null, "unused", "gemini-helium", 8192, 60, "high", true)
                .buildBody("policy", "evidence")).getAsJsonObject();
        assertEquals(JsonParser.parseString("{\"parts\": [{\"text\": \"policy\"}]}"), gemini.get("system_instruction"));
        assertEquals(JsonParser.parseString("[{\"role\": \"user\", \"parts\": [{\"text\": \"evidence\"}]}]"), gemini.get("contents"));
        assertFalse(generationConfig(new GeminiProvider(null, "unused", "gemini-helium", 8192, 60, "", true))
                .has("thinkingConfig"), "a blank thinking-level leaves thinking to the model");
    }

    @Test
    void claudeSendsAcceptedSchemaAndReadsOnlyFinishedAnswers() {
        var body = JsonParser.parseString(new ClaudeProvider(null, "unused", "claude-haiku-5-5", 8192, 60, "medium")
                .buildBody("policy", "evidence")).getAsJsonObject();
        assertEquals("policy", body.get("system").getAsString());
        assertEquals(JsonParser.parseString("[{\"role\": \"user\", \"content\": \"evidence\"}]"), body.get("messages"));
        var output = body.getAsJsonObject("output_config");
        assertEquals("medium", output.get("effort").getAsString());
        assertEquals("json_schema", output.getAsJsonObject("format").get("type").getAsString());
        var schema = output.getAsJsonObject("format").getAsJsonObject("schema");
        assertFalse(schema.toString().contains("minimum") || schema.toString().contains("maximum"));
        // Only the score bounds may differ from the shared schema, which must keep its own.
        var finding = schema.getAsJsonObject("properties").getAsJsonObject("findings").getAsJsonObject("items").getAsJsonObject("properties");
        for (String score : List.of("severity", "confidence")) {
            finding.getAsJsonObject(score).addProperty("minimum", 0);
            finding.getAsJsonObject(score).addProperty("maximum", 100);
        }
        assertEquals(Policy.schema(), schema);
        assertFalse(new ClaudeProvider(null, "unused", "claude-haiku-5-5", 8192, 60, "").buildBody("policy", "evidence").contains("effort"));

        String answer = "{\"stop_reason\": \"%s\", \"content\": [{\"type\": \"thinking\", \"thinking\": \"\"}, {\"type\": \"text\", \"text\": \"{}\"}]}";
        assertEquals("{}", ClaudeProvider.extractText(answer.formatted("end_turn")));
        for (String stop : new String[]{"refusal", "max_tokens", "schema_enforcement_failed"}) {
            assertThrows(IllegalStateException.class, () -> ClaudeProvider.extractText(answer.formatted(stop)));
        }
        assertThrows(IllegalStateException.class, () -> ClaudeProvider.extractText("{\"stop_reason\": \"end_turn\", \"content\": []}"));
    }

    @Test
    void anAnswerCutShortIsRejectedEvenWhenItsJsonIsComplete() {
        String openai = "{\"choices\": [{\"finish_reason\": %s, \"message\": {\"content\": \"{}\"}}]}";
        assertEquals("{}", OpenAiProvider.extractText(openai.formatted("\"stop\"")));
        String gemini = "{\"candidates\": [{\"finishReason\": %s, \"content\": {\"parts\": [{\"text\": \"{}\"}]}}]}";
        assertEquals("{}", GeminiProvider.extractText(gemini.formatted("\"STOP\"")));
        for (String reason : List.of("\"length\"", "\"content_filter\"", "null")) {
            assertThrows(IllegalStateException.class, () -> OpenAiProvider.extractText(openai.formatted(reason)));
        }
        for (String reason : List.of("\"MAX_TOKENS\"", "\"SAFETY\"", "null")) {
            assertThrows(IllegalStateException.class, () -> GeminiProvider.extractText(gemini.formatted(reason)));
        }
        assertThrows(IllegalStateException.class, () -> ClaudeProvider.extractText("{\"stop_reason\": null, \"content\": []}"));
    }

    @Test
    void thePrimaryProviderIsAskedFirstAndTheOthersKeepTheirOrder() {
        AiProvider openai = new OpenAiProvider(null, "", "", 1, 1, "");
        AiProvider gemini = new GeminiProvider(null, "", "", 1, 1, "", true);
        AiProvider claude = new ClaudeProvider(null, "", "", 1, 1, "");
        var all = List.of(gemini, claude, openai);
        assertEquals(all, AiJudge.primaryFirst(all, "gemini"));
        assertEquals(List.of(openai, gemini, claude), AiJudge.primaryFirst(all, "OPENAI"));
        assertEquals(List.of(claude, gemini, openai), AiJudge.primaryFirst(all, "CLAUDE"));
        assertEquals(all, AiJudge.primaryFirst(all, "ANTHROPIC"));
    }

    private static JsonObject generationConfig(GeminiProvider gemini) {
        return JsonParser.parseString(gemini.buildBody("policy", "evidence")).getAsJsonObject()
                .getAsJsonObject("generationConfig");
    }
}
