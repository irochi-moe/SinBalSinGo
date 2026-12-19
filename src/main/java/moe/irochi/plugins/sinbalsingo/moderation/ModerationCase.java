package moe.irochi.plugins.sinbalsingo.moderation;

import moe.irochi.plugins.sinbalsingo.ChatHistory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class ModerationCase {

    public enum AssessmentState { PENDING, RUNNING, COMPLETE, FAILED }

    public enum ReviewState { NONE, PENDING, SENT, DELIVERY_FAILED, RESOLVED }

    public enum Decision { NONE, DISMISSED, CONFIRMED, AUTOMATIC }

    public enum Enforcement { NONE, READY, DISPATCHING, CONFIRMED, FAILED, UNKNOWN }

    public record Report(UUID reporter, String name, String reason, long time) {}

    public record Audit(String actor, String action, long time) {}

    public String id = UUID.randomUUID().toString();
    public long created = System.currentTimeMillis();
    public UUID target;
    public String name;
    // Empty until the AI has assessed the case.
    public String policyVersion = "";
    public List<ChatHistory.Entry> evidence = List.of();
    public Set<String> fresh = new HashSet<>();
    public List<Report> reports = new ArrayList<>();
    public Assessment assessment;
    public AssessmentState assessmentState = AssessmentState.PENDING;
    public ReviewState reviewState = ReviewState.NONE;
    public Decision decision = Decision.NONE;
    public Enforcement enforcement = Enforcement.NONE;
    public List<Audit> audit = new ArrayList<>();
    // Punishments offered to moderators, lightest first; chosen is the recommendation until a moderator picks one.
    public List<Routing.Action> actions = List.of();
    public int recommended;
    public Routing.Action chosen;
    public boolean automaticCandidate;
    public String discordGuild = "";
    public String discordChannel = "";
    public String discordMessage = "";
    // The chat thread is posted once; the id is kept so a failed post resumes in the same thread.
    public String discordThread = "";
    public boolean discordThreadPosted;
    public boolean discordDirty;
    public int assessmentAttempts;
    public int deliveryAttempts;
    public long retryAfter;
    public String failure = "";
    public String executionOutcome = "";

    public boolean pending() {
        return decision == Decision.NONE;
    }

    /** The findings moderators see: violations, or possible ones, that cite this case's new evidence. */
    public List<Assessment.Finding> reviewableFindings() {
        return assessment.findings().stream().filter(f -> Routing.reviewable(f, fresh)).toList();
    }

    public int maxSeverity() {
        return reviewableFindings().stream().mapToInt(Assessment.Finding::severity).max().orElse(0);
    }

    /** Only our own rule names, never player or AI text, reach a command: "욕설, 인신공격 및 성희롱". */
    public String reason(boolean korean) {
        List<String> names = reviewableFindings().stream().map(f -> Policy.name(f.ruleId(), korean)).distinct().toList();
        if (names.size() < 2) return String.join("", names);
        String phrase = String.join(", ", names.subList(0, names.size() - 1)) + (korean ? " 및 " : " and ")
                + names.get(names.size() - 1);
        return korean ? phrase : phrase.charAt(0) + phrase.substring(1).toLowerCase(Locale.ROOT);
    }
}
