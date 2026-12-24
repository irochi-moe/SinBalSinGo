package moe.irochi.plugins.sinbalsingo;

import moe.irochi.plugins.sinbalsingo.ai.AiJudge;
import moe.irochi.plugins.sinbalsingo.ai.AiProvider;
import moe.irochi.plugins.sinbalsingo.ai.ClaudeProvider;
import moe.irochi.plugins.sinbalsingo.ai.GeminiProvider;
import moe.irochi.plugins.sinbalsingo.ai.OpenAiProvider;
import moe.irochi.plugins.sinbalsingo.commands.ReportCommand;
import moe.irochi.plugins.sinbalsingo.commands.SinBalSinGoCommand;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationService;
import moe.irochi.plugins.sinbalsingo.listeners.ChatLogListener;
import moe.irochi.plugins.sinbalsingo.listeners.GuRoYeokSiBalHook;
import org.bstats.bukkit.Metrics;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Settings are read without inline defaults: a key missing from the server's config.yml falls back to the bundled
 * config.yml, so each default is written once.
 */
public final class SinBalSinGo extends JavaPlugin {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private LanguageManager languageManager;
    private ChatHistory chatHistory;
    private AiJudge aiJudge;
    private ModerationService moderation;

    private volatile boolean logCancelledChat;
    private volatile boolean logKills;
    private volatile List<String> whisperCommandPrefixes;
    private volatile List<String> replyCommandPrefixes;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        languageManager = new LanguageManager(this);
        chatHistory = new ChatHistory();
        aiJudge = new AiJudge(getLogger());
        applyConfig();
        try {
            moderation = new ModerationService(this);
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            getLogger().severe("신고 처리를 시작하지 못해 플러그인을 비활성화합니다: " + reason);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        ChatLogListener chatLogListener = new ChatLogListener(this);
        getServer().getPluginManager().registerEvents(chatLogListener, this);
        if (getServer().getPluginManager().isPluginEnabled("GuRoYeokSiBal")) {
            try {
                getServer().getPluginManager().registerEvents(new GuRoYeokSiBalHook(chatLogListener), this);
                getLogger().info("GuRoYeokSiBal 감지 — 차단 사유·공개 채널 연동 활성화");
            } catch (LinkageError old) {
                getLogger().warning("GuRoYeokSiBal이 v1.2보다 오래되어 연동하지 않습니다.");
            }
        }
        register("report", new ReportCommand(this));
        register("sinbalsingo", new SinBalSinGoCommand(this));

        if (getConfig().getBoolean("bstats")) {
            new Metrics(this, 34367);
        }
    }

    private <T extends CommandExecutor & TabCompleter> void register(String name, T handler) {
        PluginCommand command = Objects.requireNonNull(getCommand(name), name);
        command.setExecutor(handler);
        command.setTabCompleter(handler);
    }

    private void applyConfig() {
        languageManager.load(getConfig().getString("fallback-language"));
        chatHistory.configure(getConfig().getInt("history-max-entries"), getConfig().getInt("history-max-age-minutes"));
        aiJudge.configure(buildProviders());

        logCancelledChat = getConfig().getBoolean("log-cancelled-chat");
        logKills = getConfig().getBoolean("log-kills");
        whisperCommandPrefixes = commandPrefixes("whisper-commands");
        replyCommandPrefixes = commandPrefixes("reply-commands");

        if (!aiJudge.isConfigured()) {
            getLogger().warning("AI API 키가 없습니다 — 신고는 저장되지만 판정은 대기/실패 상태로 남습니다.");
        }
        getLogger().info("준비 완료 — 제공자: " + aiJudge.describeProviders("미설정"));
    }

    private List<String> commandPrefixes(String key) {
        return getConfig().getStringList(key).stream()
                .map(cmd -> "/" + cmd.trim().toLowerCase(Locale.ROOT) + " ")
                .toList();
    }

    private List<AiProvider> buildProviders() {
        int maxTokens = Math.max(1, getConfig().getInt("ai.max-tokens"));
        int timeout = Math.max(1, getConfig().getInt("ai.timeout-seconds"));
        List<AiProvider> providers = List.of(
                new GeminiProvider(httpClient, trimmed("ai.gemini.api-key"), trimmed("ai.gemini.model"), maxTokens, timeout,
                        trimmed("ai.gemini.thinking-level"), getConfig().getBoolean("ai.gemini.safety-block-none")),
                new ClaudeProvider(httpClient, trimmed("ai.claude.api-key"), trimmed("ai.claude.model"), maxTokens, timeout,
                        trimmed("ai.claude.effort")),
                new OpenAiProvider(httpClient, trimmed("ai.openai.api-key"), trimmed("ai.openai.model"), maxTokens, timeout,
                        trimmed("ai.openai.reasoning-effort")));

        String primary = trimmed("ai.primary-provider");
        if (providers.stream().noneMatch(p -> p.name().equalsIgnoreCase(primary))) {
            getLogger().warning("ai.primary-provider를 알 수 없어 GEMINI를 먼저 사용합니다: " + primary);
        }
        List<AiProvider> ordered = AiJudge.primaryFirst(providers, primary);
        return getConfig().getBoolean("ai.fallback-enabled") ? ordered : List.of(ordered.get(0));
    }

    private String trimmed(String key) {
        return getConfig().getString(key).trim();
    }

    public void reloadPluginConfig() {
        reloadConfig();
        applyConfig();
    }

    public LanguageManager getLanguageManager() {
        return languageManager;
    }

    public ChatHistory getChatHistory() {
        return chatHistory;
    }

    public AiJudge getAiJudge() {
        return aiJudge;
    }

    public ModerationService getModeration() {
        return moderation;
    }

    public boolean isLogCancelledChat() {
        return logCancelledChat;
    }

    public boolean isLogKills() {
        return logKills;
    }

    public List<String> getWhisperCommandPrefixes() {
        return whisperCommandPrefixes;
    }

    public List<String> getReplyCommandPrefixes() {
        return replyCommandPrefixes;
    }

    public int getReportCooldownSeconds() {
        return getConfig().getInt("report-cooldown-seconds");
    }

    public int getContextMaxEntries() {
        return Math.max(1, Math.min(300, getConfig().getInt("context-max-entries")));
    }

    @Override
    public void onDisable() {
        if (moderation != null) moderation.close();
    }
}
