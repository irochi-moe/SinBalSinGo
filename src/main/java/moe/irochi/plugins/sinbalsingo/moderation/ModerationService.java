package moe.irochi.plugins.sinbalsingo.moderation;

import moe.irochi.plugins.sinbalsingo.ChatHistory;
import moe.irochi.plugins.sinbalsingo.LanguageManager;
import moe.irochi.plugins.sinbalsingo.SinBalSinGo;
import moe.irochi.plugins.sinbalsingo.discord.DiscordReviewBot;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.AssessmentState;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Enforcement;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Report;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.ReviewState;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.stream.Collectors;

public final class ModerationService implements AutoCloseable {

    private record Dispatch(Enforcement result, String detail) {}

    private final SinBalSinGo plugin;
    public final CaseStore store;
    public final CaseEngine engine;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SinBalSinGo-cases");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> assessing = new HashSet<>();
    private final Set<String> delivering = new HashSet<>();
    private final Routing.Config config;
    private final boolean automatic;
    private final boolean koreanReason;
    private final int maxAttempts;
    private final int retrySeconds;
    private final int deleteAfterDays;
    private final DiscordReviewBot bot;

    public ModerationService(SinBalSinGo plugin) throws IOException {
        this.plugin = plugin;
        var cfg = plugin.getConfig();
        Path root = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        Path storage = root.resolve(cfg.getString("moderation.persistence-directory")).normalize();
        if (!storage.startsWith(root)) throw new IllegalArgumentException("moderation.persistence-directory는 플러그인 폴더 안이어야 합니다.");
        automatic = cfg.getBoolean("moderation.automatic-enforcement");
        maxAttempts = Math.max(1, cfg.getInt("moderation.max-attempts"));
        retrySeconds = Math.max(5, cfg.getInt("moderation.retry-seconds"));
        deleteAfterDays = Math.max(1, cfg.getInt("moderation.delete-after-days"));
        // Falling back to the bundled defaults here would turn automatic punishment back on for rules the owner had switched off.
        if (cfg.contains("moderation.rules", true)) {
            throw new IllegalArgumentException("moderation.rules는 더 쓰지 않습니다. 자동 처벌할 규칙을 "
                    + "moderation.automatic-rules에, 확신도를 moderation.automatic-confidence에 옮기고 moderation.rules를 지우세요.");
        }
        int confidence = cfg.getInt("moderation.automatic-confidence");
        if (!cfg.isInt("moderation.automatic-confidence") || confidence < 0 || confidence > 100) {
            throw new IllegalArgumentException("moderation.automatic-confidence는 0~100인 정수여야 합니다.");
        }
        // getStringList answers anything but a list with the bundled default, which would switch all four rules on.
        if (!cfg.isList("moderation.automatic-rules")) {
            throw new IllegalArgumentException("moderation.automatic-rules는 [R01, R10] 같은 목록이어야 합니다. 비우려면 []로 적으세요.");
        }
        Set<String> automaticRules = cfg.getStringList("moderation.automatic-rules").stream()
                .map(id -> id.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        if (!Policy.rules().stream().map(Policy.Rule::id).toList().containsAll(automaticRules)) {
            throw new IllegalArgumentException("moderation.automatic-rules에 없는 규칙이 있습니다: " + automaticRules);
        }
        config = new Routing.Config(automaticRules, confidence, actions(cfg));
        koreanReason = "ko".equals(cfg.getString("moderation.reason-language"));

        store = new CaseStore(storage);
        engine = new CaseEngine(store);
        bot = new DiscordReviewBot(plugin, this);
        worker.scheduleWithFixedDelay(() -> safe(this::tick), 2, 5, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(() -> safe(this::deleteExpired), 0, 1, TimeUnit.HOURS);
    }

    /** An entry that looks wrong stops the plugin from starting. */
    private static List<Routing.Action> actions(ConfigurationSection cfg) {
        List<Routing.Action> actions = new ArrayList<>();
        for (Map<?, ?> item : cfg.getMapList("moderation.actions")) {
            Map<String, String> labels = Routing.labels(item.get("label"));
            // Shown where a language has no name: ko, else the first listed.
            String label = item.get("label") instanceof Map<?, ?>
                    ? labels.getOrDefault("ko", labels.values().stream().findFirst().orElse(""))
                    : Objects.toString(item.get("label"), "").trim();
            String command = Objects.toString(item.get("command"), "").trim();
            // Anything but a whole number is -1, which the check below rejects.
            int minSeverity = item.get("min-severity") instanceof Integer n ? n : -1;
            int lighter = actions.isEmpty() ? 0 : actions.get(actions.size() - 1).minSeverity();
            boolean validLabel = !label.isEmpty() && label.length() <= 80
                    && labels.values().stream().allMatch(name -> !name.isEmpty() && name.length() <= 80);
            // A console command on one line, with no placeholder other than the documented three.
            boolean validCommand = command.length() <= 1000 && !command.startsWith("/")
                    && command.chars().noneMatch(ch -> ch < 32)
                    && !command.replace("{uuid}", "").replace("{target}", "").replace("{reason}", "").matches(".*[{}].*");
            if (!validLabel || !validCommand || minSeverity < lighter || minSeverity > 100) {
                throw new IllegalArgumentException("moderation.actions의 처벌이 잘못되었습니다: " + label);
            }
            actions.add(new Routing.Action(label, command, minSeverity, Boolean.TRUE.equals(item.get("automatic")), labels));
        }
        if (actions.isEmpty() || actions.get(0).minSeverity() != 0) {
            throw new IllegalArgumentException("moderation.actions의 첫 처벌은 min-severity가 0이어야 합니다.");
        }
        // Discord holds 25 buttons on a message, and one is "no violation".
        if (actions.size() > 24) throw new IllegalArgumentException("moderation.actions의 처벌은 24개까지 적을 수 있습니다.");
        return List.copyOf(actions);
    }

    public boolean discordConfigured() {
        return bot.isConfigured();
    }

    public void execute(Runnable task) {
        try {
            worker.execute(() -> safe(task));
        } catch (RejectedExecutionException stopped) {
            // Persisted in-flight work is recovered on restart.
        }
    }

    private void safe(Runnable task) {
        try {
            task.run();
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "신고 처리 작업 실패 — 진행 상태는 저장되어 있습니다.", e);
        }
    }

    public void submit(UUID target, String name, List<ChatHistory.Entry> context, Report report) {
        execute(() -> {
            try {
                engine.submit(target, name, context, report);
            } catch (RuntimeException e) {
                feedback(report.reporter(), "submission-failed");
                throw e;
            }
            feedback(report.reporter(), "submitted");
            tick();
        });
    }

    public void tick() {
        long now = System.currentTimeMillis();
        for (ModerationCase c : store.all()) {
            // Work still queued at shutdown must not claim a punishment the server can no longer run.
            if (!plugin.isEnabled()) return;
            if (c.enforcement == Enforcement.READY) enforce(c.id);
            if (c.pending() && c.assessmentState != AssessmentState.COMPLETE && c.assessmentAttempts < maxAttempts
                    && now >= c.retryAfter && assessing.add(c.id)) {
                assess(c);
            }
            // Waiting for the connection must not use up the delivery attempts.
            if (bot.isConnected() && c.assessmentState == AssessmentState.COMPLETE && c.chosen != null
                    && (c.discordMessage.isEmpty() || c.discordDirty || !c.discordThreadPosted)
                    && c.deliveryAttempts < maxAttempts && now >= c.retryAfter && delivering.add(c.id)) {
                deliver(c.id);
            }
        }
    }

    private void deliver(String id) {
        CompletableFuture<Void> delivery;
        try {
            // JDA checks channel permissions before sending and throws synchronously; handle it like any delivery failure.
            delivery = bot.deliver(store.update(id, x -> x.deliveryAttempts++));
        } catch (RuntimeException e) {
            delivery = CompletableFuture.failedFuture(e);
        }
        delivery.whenComplete((ignored, error) -> execute(() -> {
            delivering.remove(id);
            if (error == null) return;
            Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            String reason = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            plugin.getLogger().warning("Discord 전송 실패 (사건 " + id + "): " + reason);
            ModerationCase failed = store.update(id, x -> {
                x.failure = "DISCORD_DELIVERY";
                x.retryAfter = retryAt();
                if (x.pending() && x.discordMessage.isEmpty()) x.reviewState = ReviewState.DELIVERY_FAILED;
            });
            notifyStaff(failed, "delivery-failed");
        }));
    }

    private void assess(ModerationCase c) {
        try {
            store.update(c.id, x -> {
                x.assessmentAttempts++;
                x.assessmentState = AssessmentState.RUNNING;
            });
        } catch (RuntimeException e) {
            assessing.remove(c.id);
            throw e;
        }
        plugin.getAiJudge().judge(c.target, c.name, c.reports, c.evidence, c.fresh)
                .whenComplete((assessment, error) -> execute(() -> {
                    assessing.remove(c.id);
                    try {
                        if (error == null) engine.assessed(c.id, assessment, config, automatic);
                        else assessmentFailed(c.id, "AI_OR_SCHEMA");
                    } catch (RuntimeException e) {
                        try {
                            assessmentFailed(c.id, "ASSESSMENT_ROUTING_OR_STORAGE");
                        } catch (RuntimeException persistenceFailure) {
                            e.addSuppressed(persistenceFailure);
                        }
                        throw e;
                    }
                    // Outside the try: a notice or delivery failure must not mark a completed assessment as failed.
                    notifyStaff(store.get(c.id));
                    tick();
                }));
    }

    private void assessmentFailed(String id, String failure) {
        store.update(id, x -> {
            x.assessmentState = AssessmentState.FAILED;
            x.failure = failure;
            x.retryAfter = retryAt();
        });
    }

    private long retryAt() {
        return System.currentTimeMillis() + retrySeconds * 1000L;
    }

    private void enforce(String id) {
        ModerationCase c = engine.claimEnforcement(id);
        if (c == null) return;
        String reason = c.reason(koreanReason);
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> {
            Dispatch outcome = dispatch(c, reason);
            execute(() -> {
                engine.dispatchResult(id, outcome.result(), outcome.detail());
                ModerationCase resolved = store.get(id);
                if (outcome.result() == Enforcement.CONFIRMED) {
                    resolved.reports.stream().map(Report::reporter).distinct()
                            .forEach(reporter -> feedback(reporter, "action-taken"));
                }
                notifyStaff(resolved);
                tick();
            });
        });
    }

    /** The punished player hears only from the punishment plugin. */
    private Dispatch dispatch(ModerationCase c, String reason) {
        if (c.chosen.command().isBlank()) return new Dispatch(Enforcement.CONFIRMED, "No command configured");
        try {
            String name = plugin.getServer().getOfflinePlayer(c.target).getName();
            // Floodgate puts a "." before Bedrock names.
            if (name == null || !name.matches("\\.?[A-Za-z0-9_]{1,16}") || !name.equals(c.name)) {
                return new Dispatch(Enforcement.FAILED, "Identity validation failed; not dispatched");
            }
            String command = c.chosen.command().replace("{uuid}", c.target.toString()).replace("{target}", name)
                    .replace("{reason}", reason);
            if (!plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), command)) {
                return new Dispatch(Enforcement.FAILED, "Command dispatcher returned false");
            }
            return new Dispatch(Enforcement.CONFIRMED, "Command dispatched: " + command);
        } catch (Exception e) {
            return new Dispatch(Enforcement.UNKNOWN, "Exception during dispatch; verify externally; do not replay");
        }
    }

    private void deleteExpired() {
        // Assessment and delivery callbacks still expect their case; it is deleted on the next pass.
        int deleted = store.deleteOlderThan(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(deleteAfterDays),
                id -> assessing.contains(id) || delivering.contains(id));
        if (deleted > 0) {
            plugin.getLogger().info("보관 기간 " + deleteAfterDays + "일이 지난 사건 " + deleted + "개를 삭제했습니다.");
        }
    }

    public void notifyStaff(ModerationCase c) {
        notifyStaff(c, StaffNotice.of(c));
    }

    private void notifyStaff(ModerationCase c, String notice) {
        if (!plugin.isEnabled()) return;
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> {
            // Read on each notice so /sinbalsingo reload applies.
            if (!plugin.getConfig().getBoolean(StaffNotice.notifySwitch(notice))) return;
            for (Player staff : plugin.getServer().getOnlinePlayers()) {
                staff.getScheduler().run(plugin, t -> {
                    if (staff.hasPermission("irochi.sinbalsingo.notify")) {
                        LanguageManager lang = plugin.getLanguageManager();
                        String name = c.chosen == null ? "" : c.chosen.labelIn(lang.languageOf(staff), lang.fallbackLanguage());
                        Map<String, String> placeholders = Map.of("target", MiniMessage.miniMessage().escapeTags(c.name), "action", name, "case", c.id);
                        staff.sendMessage(lang.get(staff, "moderation.notify." + notice, placeholders));
                    }
                }, null);
            }
        });
    }

    private void feedback(UUID id, String key) {
        if (!plugin.isEnabled()) return;
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> {
            Player p = plugin.getServer().getPlayer(id);
            if (p != null) {
                p.getScheduler().run(plugin, t -> p.sendMessage(plugin.getLanguageManager().get(p, "moderation." + key)), null);
            }
        });
    }

    public void export() {
        execute(() -> {
            store.export(plugin.getDataFolder().toPath().resolve("evaluation.jsonl"));
            plugin.getLogger().info("관리 작업 완료 — export: evaluation.jsonl에 저장했습니다.");
        });
    }

    /** Gives every case its attempts back, for use once an AI or Discord outage is fixed. */
    public void retryAll() {
        execute(() -> {
            long now = System.currentTimeMillis();
            for (ModerationCase c : store.all()) {
                // Each rewrite costs two fsyncs, so skip cases with nothing to reset.
                if (c.deliveryAttempts == 0 && c.retryAfter <= now
                        && (c.assessmentState == AssessmentState.COMPLETE || c.assessmentAttempts == 0)) continue;
                store.update(c.id, x -> {
                    x.assessmentAttempts = 0;
                    x.deliveryAttempts = 0;
                    x.retryAfter = 0;
                });
            }
            tick();
            plugin.getLogger().info("관리 작업 완료 — retry: 모든 신고의 시도 횟수를 초기화했습니다.");
        });
    }

    @Override
    public void close() {
        bot.close();
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) worker.shutdownNow();
            store.close();
        } catch (Exception e) {
            plugin.getLogger().severe("신고 저장소를 닫지 못했습니다.");
        }
    }
}
