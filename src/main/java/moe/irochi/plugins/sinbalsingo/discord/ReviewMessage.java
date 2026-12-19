package moe.irochi.plugins.sinbalsingo.discord;

import moe.irochi.plugins.sinbalsingo.ChatHistory;
import moe.irochi.plugins.sinbalsingo.moderation.Assessment;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Audit;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Decision;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;
import moe.irochi.plugins.sinbalsingo.moderation.Routing;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/**
 * The card holds the AI's reading and the decision; the thread holds the original chat, which never changes. Player
 * and AI text is escaped so it cannot format, link or mention.
 */
public final class ReviewMessage {

    private static final int GREY = 0x95A5A6, GREEN = 0x2ECC71, BLUE = 0x3498DB, ORANGE = 0xE67E22, RED = 0xE74C3C;

    private record Status(int color, String title, String detail) {}

    private final boolean korean;

    public ReviewMessage(boolean korean) {
        this.korean = korean;
    }

    String tr(String ko, String en) {
        return korean ? ko : en;
    }

    public MessageEmbed card(ModerationCase c) {
        Status status = status(c);
        // The recommendation follows the most severe finding, so that one is shown first and cut last.
        List<Assessment.Finding> findings = c.reviewableFindings().stream()
                .sorted(Comparator.comparingInt(Assessment.Finding::severity).reversed()).toList();
        Set<String> cited = findings.stream().flatMap(f -> f.evidenceIds().stream()).collect(Collectors.toSet());
        List<String> quoted = c.evidence.stream().filter(e -> cited.contains(e.id())).map(e -> line(c, e)).toList();
        return new EmbedBuilder().setColor(status.color()).setTitle(plain(c.name) + " · " + status.title())
                .addField(tr("문제가 된 발언", "Reported messages"),
                        fit(quoted, tr("외 {n}개는 스레드에서 볼 수 있습니다.", "{n} more in the thread.")), false)
                .addField(tr("AI 판단", "AI findings"),
                        fit(findings(c, findings), tr("외 {n}줄은 생략했습니다.", "{n} more lines left out.")), false)
                .addField(tr("처벌", "Punishment"), status.detail(), false)
                .setFooter(tr("신고: ", "Reported by: ") + reporters(c) + " · #" + c.id.substring(0, 8))
                .setTimestamp(Instant.ofEpochMilli(c.created)).build();
    }

    public List<ActionRow> controls(ModerationCase c) {
        if (!c.pending()) return List.of();
        String prefix = c.id + ":";
        List<Button> buttons = new ArrayList<>();
        Routing.Action recommended = c.actions.get(c.recommended);
        String recommendedLabel = c.actions.size() == 1
                ? tr("위반 맞음 · ", "Violation · ") + punishment(recommended)
                : punishment(recommended) + tr(" (추천)", " (recommended)");
        buttons.add(Button.danger(prefix + "confirm:" + c.recommended, clip(recommendedLabel, Button.LABEL_MAX_LENGTH)));
        for (int i = 0; i < c.actions.size(); i++) {
            if (i != c.recommended) {
                buttons.add(Button.secondary(prefix + "confirm:" + i, clip(punishment(c.actions.get(i)), Button.LABEL_MAX_LENGTH)));
            }
        }
        buttons.add(Button.success(prefix + "dismiss", tr("문제 없음", "No violation")));
        return ActionRow.partitionOf(buttons);
    }

    public String threadName(ModerationCase c) {
        return tr(c.name + " 신고", "Report: " + c.name);
    }

    /** The whole chat as thread messages, split on line ends so each fits Discord's limit. A file would have to be downloaded on mobile. */
    public List<String> chat(ModerationCase c) {
        List<String> messages = new ArrayList<>();
        StringBuilder b = new StringBuilder(tr("**채팅 원문** · ▶ = 신고 대상의 발언\n-# 신고 시점 전후 일부만 담겨 있습니다. 귓속말은 신고자와 신고 대상이 주고받은 것만 있습니다.\n",
                "**Original chat** · ▶ = the reported player\n-# Only part of the chat around the report. Whispers only between the reporter and the player.\n"));
        for (ChatHistory.Entry e : c.evidence) {
            String message = text(oneLine(e.message()), 800);
            String line = (c.target.equals(e.senderId()) ? "▶ " : "") + "<t:" + e.time() / 1000 + ":T> " + switch (e.type()) {
                case CHAT -> "**" + plain(e.sender()) + "**: " + message;
                case WHISPER -> tr("[귓속말] ", "[whisper] ") + "**" + plain(e.sender()) + "** → " + plain(e.recipient()) + ": " + message;
                case KILL -> tr("[처치] ", "[kill] ") + "**" + plain(e.sender()) + "** → " + plain(e.recipient())
                        + (message.isEmpty() ? "" : tr(" · 무기 이름: ", " · weapon name: ") + message);
            } + notes(c, e);
            if (b.length() + line.length() + 1 > Message.MAX_CONTENT_LENGTH) {
                messages.add(b.toString());
                b.setLength(0);
            }
            b.append(line).append('\n');
        }
        messages.add(b.toString());
        return messages;
    }

    /** Findings only cite the reported player, so the sender is left out. */
    private String line(ModerationCase c, ChatHistory.Entry e) {
        String message = text(oneLine(e.message()), 300);
        String body = switch (e.type()) {
            case CHAT -> message;
            case WHISPER -> tr("귓속말 → ", "Whisper to ") + plain(e.recipient()) + ": " + message;
            case KILL -> plain(e.recipient()) + tr(" 처치", " killed")
                    + (message.isEmpty() ? "" : tr(", 무기 이름: ", ", weapon name: ") + message);
        };
        return "<t:" + e.time() / 1000 + ":t>  " + body + notes(c, e);
    }

    /** What happened to a message besides being said, ready to follow it on its line. */
    private String notes(ModerationCase c, ChatHistory.Entry e) {
        List<String> notes = new ArrayList<>();
        if (e.filtered()) notes.add(tr("필터에 막힘", "blocked by filter"));
        if (e.blocked()) notes.add(tr("다른 플러그인이 막음", "blocked by another plugin"));
        if (c.target.equals(e.senderId()) && !c.fresh.contains(e.id())) {
            notes.add(tr("이전 신고에서 처리됨", "handled in an earlier case"));
        }
        return notes.isEmpty() ? "" : "  *(" + String.join(", ", notes) + ")*";
    }

    /** One line per finding, and under it the one thing a moderator most needs to check. */
    private List<String> findings(ModerationCase c, List<Assessment.Finding> findings) {
        List<String> lines = new ArrayList<>();
        for (Assessment.Finding f : findings) {
            // Only violations and possible ones are reviewable.
            String verdict = f.status() == Assessment.Status.ESTABLISHED ? tr("위반 확실", "Clear violation")
                    : tr("위반 의심", "Possible violation");
            lines.add("**" + Policy.name(f.ruleId(), korean) + "** · " + verdict + " — " + text(oneLine(f.explanation()), 200));
            // A possible violation always comes with a question; a clear one has none.
            String check = Routing.citesWeaponName(f, c.evidence)
                    ? tr("무기 이름이 근거입니다. 이 플레이어가 직접 지었는지, 다른 사람에게 보였는지 확인하세요.",
                            "This relies on a weapon name. Check that this player named it and that others saw it.")
                    : Routing.lacksPattern(f) ? tr("발언이 하나뿐입니다. 반복된 괴롭힘인지 확인하세요.",
                            "Only one message is cited. Check that the harassment was repeated.")
                    : f.questions().isEmpty() ? null : text(oneLine(f.questions().get(0)), 150);
            if (check != null) lines.add(tr("↳ 확인할 점: ", "↳ To check: ") + check);
        }
        return lines;
    }

    /** Joins whole lines within one field value, then says how many were left out. */
    private static String fit(List<String> lines, String rest) {
        // Keeps room for the line that counts what was left out.
        int room = MessageEmbed.VALUE_MAX_LENGTH - rest.length() - 10;
        StringJoiner out = new StringJoiner("\n");
        int shown = 0;
        for (String line : lines) {
            if (out.length() + line.length() + 1 > room) break;
            out.add(line);
            shown++;
        }
        if (shown < lines.size()) out.add("… " + rest.replace("{n}", String.valueOf(lines.size() - shown)));
        return out.toString();
    }

    private String reporters(ModerationCase c) {
        List<String> names = c.reports.stream()
                .map(r -> r.name() + (r.reason().isBlank() ? "" : "(" + clip(oneLine(r.reason()), 40) + ")"))
                .distinct().toList();
        return String.join(", ", names.subList(0, Math.min(3, names.size())))
                + (names.size() > 3 ? tr(" 외 " + (names.size() - 3) + "명", " +" + (names.size() - 3)) : "");
    }

    private Status status(ModerationCase c) {
        Optional<Audit> decision = c.audit.stream().filter(a -> Set.of("confirm", "dismiss").contains(a.action()))
                .reduce((a, b) -> b);
        String who = decision.map(a -> a.actor().matches("\\d+") ? "<@" + a.actor() + ">" : plain(a.actor()))
                .orElse(tr("관리자", "A moderator"));
        String when = decision.map(a -> " (<t:" + a.time() / 1000 + ":R>)").orElse("");
        if (c.decision == Decision.DISMISSED) {
            return new Status(GREY, tr("문제 없음", "No violation"),
                    tr(who + " 님이 위반이 아니라고 판단했습니다" + when + ". 처벌하지 않습니다.",
                            who + " found no violation" + when + ". No punishment."));
        }
        if (c.decision == Decision.NONE) {
            return new Status(ORANGE, tr("검토 대기", "Awaiting review"),
                    tr("AI 추천: ", "AI recommends: ") + plain(punishment(c.actions.get(c.recommended))));
        }
        String decided = c.decision == Decision.AUTOMATIC ? tr("자동 처벌 대상이라 바로 처리했습니다.", "Handled automatically.")
                : tr(who + " 님이 위반으로 판정했습니다" + when + ".", who + " confirmed the violation" + when + ".");
        String name = plain(punishment(c.chosen));
        return switch (c.enforcement) {
            case CONFIRMED -> new Status(GREEN, tr("처벌 완료", "Punishment applied"),
                    decided + " " + tr(name + " 처벌을 적용했습니다.", name + " was applied."));
            case FAILED -> new Status(RED, tr("처벌 실패", "Punishment failed"), decided + " "
                    + tr(name + " 처벌을 실행하지 못했습니다. 직접 처리하세요.", name + " couldn't be applied. Handle it manually."));
            case UNKNOWN -> new Status(RED, tr("결과 불명", "Result unknown"), decided + " " + tr(
                    name + " 처벌이 적용됐는지 알 수 없습니다. 중복 처벌될 수 있으니 다시 실행하지 말고 게임에서 확인하세요.",
                    "Couldn't tell if " + name
                            + " was applied. Check in game instead of running it again, or they may be punished twice."));
            default -> new Status(BLUE, tr("처벌 중", "Applying punishment"),
                    decided + " " + tr(name + " 처벌을 실행하고 있습니다.", name + " is being applied."));
        };
    }

    private String punishment(Routing.Action action) {
        return action.labelIn(korean ? "ko" : "en");
    }

    /** Escapes every ASCII symbol so Discord shows the text literally: no formatting, links, mentions or timestamps. */
    private static String plain(String text) {
        StringBuilder b = new StringBuilder();
        for (char ch : clean(text).toCharArray()) {
            if (ch < 128 && !Character.isLetterOrDigit(ch) && !Character.isWhitespace(ch)) b.append('\\');
            b.append(ch);
        }
        return b.toString();
    }

    private static String text(String raw, int max) {
        return plain(clip(raw, max));
    }

    private static String clip(String text, int max) {
        if (text.length() <= max) return text;
        int end = Character.isHighSurrogate(text.charAt(max - 2)) ? max - 2 : max - 1;
        return text.substring(0, end) + "…";
    }

    private static String clean(String text) {
        // Direction overrides (U+202E and the like) would let a message display reversed.
        return text.replaceAll("[\\p{Cntrl}&&[^\n]]", " ").replaceAll("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "");
    }

    private static String oneLine(String text) {
        return clean(text).replaceAll("\\s+", " ").trim();
    }
}
