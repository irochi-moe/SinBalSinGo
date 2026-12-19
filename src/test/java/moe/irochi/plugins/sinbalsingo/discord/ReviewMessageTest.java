package moe.irochi.plugins.sinbalsingo.discord;

import moe.irochi.plugins.sinbalsingo.ChatHistory;
import moe.irochi.plugins.sinbalsingo.moderation.Assessment;
import moe.irochi.plugins.sinbalsingo.moderation.CaseEngine;
import moe.irochi.plugins.sinbalsingo.moderation.CaseStore;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Enforcement;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Report;
import moe.irochi.plugins.sinbalsingo.moderation.Policy;
import moe.irochi.plugins.sinbalsingo.moderation.Routing;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static moe.irochi.plugins.sinbalsingo.moderation.Assessment.Status.ESTABLISHED;
import static moe.irochi.plugins.sinbalsingo.moderation.Assessment.Status.SUSPECTED;
import static moe.irochi.plugins.sinbalsingo.moderation.Setup.rules;
import static moe.irochi.plugins.sinbalsingo.moderation.Setup.sent;
import static org.junit.jupiter.api.Assertions.*;

class ReviewMessageTest {

    static final Routing.Action WARN = new Routing.Action("경고", "litebans:warn {target} {reason}", 0, true);
    static final Routing.Action LONG_MUTE = new Routing.Action("1일 채팅 금지", "litebans:tempmute {target} 1d {reason}", 60, false);

    @TempDir Path temp;
    final UUID target = UUID.randomUUID();
    final ReviewMessage view = new ReviewMessage(true);
    final String hostile = "**굵게** @everyone <@123> [링크](https://evil.example) `코드` ||가림||";
    long clock = System.currentTimeMillis();

    static final Routing.Action MUTE = new Routing.Action("30분 채팅 금지", "litebans:tempmute {target} 30m {reason}", 30, false);

    ChatHistory.Entry entry(UUID sender, String name, ChatHistory.Type type, String text, boolean filtered) {
        return new ChatHistory.Entry(UUID.randomUUID().toString(), clock += 1000, type, sender, name,
                type == ChatHistory.Type.CHAT ? null : "Victim", text, filtered, false);
    }

    Assessment.Finding finding(String rule, Assessment.Status status, ChatHistory.Entry e, String filler) {
        return finding(rule, status, e, filler, 45);
    }

    Assessment.Finding finding(String rule, Assessment.Status status, ChatHistory.Entry e, String filler, int severity) {
        boolean suspected = status == SUSPECTED;
        return new Assessment.Finding(rule, Policy.rule(rule).category(), status, severity, suspected ? 60 : 99, List.of(e.id()),
                suspected ? List.of(filler, filler) : List.of(), List.of(),
                suspected ? List.of(filler, filler, filler, filler) : List.of(),
                filler, "checked", !suspected, List.of(new Assessment.ExceptionCheck("exception", suspected, filler)));
    }

    Assessment mixed(ChatHistory.Entry a, ChatHistory.Entry b) {
        return new Assessment(List.of(finding("R01", ESTABLISHED, a, "설명"), finding("R03", SUSPECTED, b, "설명")));
    }

    /** The thread messages joined, after checking each one can be sent. */
    String chat(ModerationCase c) {
        List<String> messages = view.chat(c);
        messages.forEach(m -> assertTrue(!m.isBlank() && m.length() <= 2000, "length " + m.length()));
        return String.join("", messages);
    }

    static String field(MessageEmbed embed, String name) {
        return embed.getFields().stream().filter(f -> name.equals(f.getName())).findFirst().orElseThrow().getValue();
    }

    List<String> buttons(ModerationCase c) {
        return view.controls(c).get(0).getButtons().stream().map(Button::getLabel).toList();
    }

    void sendable(MessageEmbed embed) {
        assertTrue(embed.isSendable(), "length " + embed.getLength());
        String text = embed.getFields().stream().map(MessageEmbed.Field::getValue).toList().toString();
        assertFalse(text.contains("[링크](https"));
        assertFalse(text.contains("<@123>"));
    }

    @Test void worstCaseFitsOneCardAndPlayerTextCannotFormat() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            List<ChatHistory.Entry> log = new ArrayList<>();
            log.add(entry(UUID.randomUUID(), "Other_Player", ChatHistory.Type.CHAT, "앞선 대화", false));
            for (int i = 0; i < 25; i++) {
                log.add(entry(target, "Bad_Guy", ChatHistory.Type.CHAT, hostile + " " + "가".repeat(200), i % 2 == 0));
            }
            log.add(entry(target, "Bad_Guy", ChatHistory.Type.KILL, "욕설 무기", false));
            var submitted = engine.submit(target, "Bad_Guy", log, new Report(UUID.randomUUID(), "Reporter", hostile, clock));
            List<Assessment.Finding> findings = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                findings.add(finding(i % 2 == 0 ? "R01" : "R03", i % 3 == 0 ? ESTABLISHED : SUSPECTED, log.get(1 + i),
                        hostile + "나".repeat(3800)));
            }
            engine.assessed(submitted.id, new Assessment(findings), rules(WARN), false);
            ModerationCase c = store.get(submitted.id);

            MessageEmbed card = view.card(c);
            sendable(card);
            assertEquals("Bad\\_Guy · 검토 대기", card.getTitle());
            assertEquals(3, card.getFields().size(), "messages, findings and the punishment, however many findings");
            assertTrue(field(card, "문제가 된 발언").contains("개는 스레드에서 볼 수 있습니다"));
            assertTrue(field(card, "AI 판단").contains("\\*\\*굵게\\*\\*") && field(card, "AI 판단").contains("줄은 생략했습니다"));
            assertEquals("AI 추천: 경고", field(card, "처벌"), "the recommendation always survives trimming");
            assertDoesNotThrow(() -> new MessageCreateBuilder().setEmbeds(card).setComponents(view.controls(c)).build());

            String chat = chat(c);
            assertTrue(view.chat(c).size() > 1, "a long chat is split, not attached");
            assertTrue(chat.contains("*(필터에 막힘)*") && chat.contains("[처치] **Bad\\_Guy** → Victim"));
            assertFalse(chat.contains("<@123>") || chat.contains("[링크](https"), "player text cannot mention or link");
            assertEquals(log.size(), chat.lines().filter(l -> l.matches("(▶ )?<t:\\d+:T> .*")).count(), "every entry is kept");
            assertFalse(chat.contains(c.id) || view.threadName(c).contains(c.id.substring(0, 8)));
        }
    }

    @Test void cardFollowsTheDecision() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            var other = entry(UUID.randomUUID(), "Bob", ChatHistory.Type.CHAT, "먼저 한 말", false);
            var a = entry(target, "Player", ChatHistory.Type.CHAT, "첫 발언", false);
            var b = entry(target, "Player", ChatHistory.Type.CHAT, "둘째 발언", true);
            var report = new Report(UUID.randomUUID(), "Reporter", "욕설", clock);
            var id = engine.submit(target, "Player", List.of(other, a, b), report).id;
            engine.assessed(id, mixed(a, b), rules(WARN, MUTE, LONG_MUTE), false);
            var c = sent(store, id);

            String quoted = field(view.card(c), "문제가 된 발언");
            assertFalse(quoted.contains("먼저 한 말"), "context lives in the thread, not the card");
            assertTrue(quoted.endsWith(":t>  둘째 발언  *(필터에 막힘)*"));
            assertEquals("**욕설** · 위반 확실 — 설명\n**인신공격** · 위반 의심 — 설명\n↳ 확인할 점: 설명", field(view.card(c), "AI 판단"));
            assertEquals("신고: Reporter(욕설) · #" + c.id.substring(0, 8), view.card(c).getFooter().getText());
            String chat = chat(c);
            assertTrue(chat.contains("> **Bob**: 먼저 한 말\n▶ <t:") && chat.endsWith("**Player**: 둘째 발언  *(필터에 막힘)*\n"));
            assertEquals(List.of("30분 채팅 금지 (추천)", "경고", "1일 채팅 금지", "문제 없음"), buttons(c));
            assertEquals("AI 추천: 30분 채팅 금지", field(view.card(c), "처벌"));

            assertTrue(engine.decide(c.id, "g", "c", "m", "123456", "confirm:0"));
            c = store.get(c.id);
            assertTrue(view.controls(c).isEmpty());
            assertEquals("Player · 처벌 중", view.card(c).getTitle());
            String result = field(view.card(c), "처벌");
            assertTrue(result.startsWith("<@123456> 님이 위반으로 판정했습니다"));
            assertTrue(result.endsWith("경고 처벌을 실행하고 있습니다."), "the moderator's pick, not the recommendation");
        }
    }

    @Test void cardReportsHowThePunishmentWent() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            var a = entry(target, "Player", ChatHistory.Type.CHAT, "발언", false);
            var id = engine.submit(target, "Player", List.of(a), new Report(UUID.randomUUID(), "Reporter", "", clock)).id;
            engine.assessed(id, new Assessment(List.of(finding("R01", ESTABLISHED, a, "설명"))), rules(WARN), true);
            assertEquals("Player · 처벌 중", view.card(store.get(id)).getTitle());
            assertTrue(view.controls(store.get(id)).isEmpty(), "an automatic case asks nothing");
            engine.claimEnforcement(id);
            engine.dispatchResult(id, Enforcement.CONFIRMED, "Command dispatched");
            assertEquals("Player · 처벌 완료", view.card(store.get(id)).getTitle());
            assertEquals("자동 처벌 대상이라 바로 처리했습니다. 경고 처벌을 적용했습니다.", field(view.card(store.get(id)), "처벌"));
            engine.dispatchResult(id, Enforcement.FAILED, "Command dispatcher returned false");
            assertEquals("Player · 처벌 실패", view.card(store.get(id)).getTitle());
            assertTrue(field(view.card(store.get(id)), "처벌").endsWith("경고 처벌을 실행하지 못했습니다. 직접 처리하세요."));
            engine.dispatchResult(id, Enforcement.UNKNOWN, "Exception during dispatch");
            assertEquals("Player · 결과 불명", view.card(store.get(id)).getTitle());
            assertTrue(field(view.card(store.get(id)), "처벌").contains("다시 실행하지 말고"));
        }
    }

    @Test void theMostSevereFindingIsShownFirst() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            var a = entry(target, "Player", ChatHistory.Type.CHAT, "뭐하노", false);
            var b = entry(target, "Player", ChatHistory.Type.CHAT, "비하", false);
            var id = engine.submit(target, "Player", List.of(a, b), new Report(UUID.randomUUID(), "Reporter", "", clock)).id;
            engine.assessed(id, new Assessment(List.of(finding("R10", ESTABLISHED, a, "설명", 10),
                    finding("R03", SUSPECTED, b, "설명", 50))), rules(WARN, MUTE), false);
            var c = store.get(id);
            assertEquals("AI 추천: 30분 채팅 금지", field(view.card(c), "처벌"));
            assertTrue(field(view.card(c), "AI 판단").startsWith("**인신공격**"), "the finding behind the recommendation leads");
        }
    }

    @Test void theLongestChatLineFitsOneMessageAndAnUnnamedWeaponAddsNothing() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            String name = "_".repeat(16);
            var said = entry(target, name, ChatHistory.Type.CHAT, "발언", false);
            var kill = entry(target, name, ChatHistory.Type.KILL, "", false);
            var named = entry(target, name, ChatHistory.Type.KILL, "!".repeat(5000), true);
            var c = engine.submit(target, name, List.of(said, kill, named), new Report(UUID.randomUUID(), "Reporter", "", clock));
            String chat = chat(c);
            assertTrue(chat.contains("→ Victim\n"), "no weapon name, no label for one");
            assertTrue(chat.contains("무기 이름: " + "\\!".repeat(799) + "…"), "a long weapon name is cut, not dropped");
        }
    }

    @Test void dismissedCardHasNoAction() throws Exception {
        try (var store = new CaseStore(temp)) {
            var engine = new CaseEngine(store);
            var a = entry(target, "Player", ChatHistory.Type.CHAT, "발언", false);
            var id = engine.submit(target, "Player", List.of(a), new Report(UUID.randomUUID(), "Reporter", "", clock)).id;
            engine.assessed(id, new Assessment(List.of(finding("R01", ESTABLISHED, a, "설명"))), rules(WARN), false);
            var c = sent(store, id);
            assertEquals(List.of("위반 맞음 · 경고", "문제 없음"), buttons(c));
            assertTrue(engine.decide(id, "g", "c", "m", "123456", "dismiss"));
            c = store.get(id);
            assertEquals("Player · 문제 없음", view.card(c).getTitle());
            assertTrue(field(view.card(c), "처벌").startsWith("<@123456> 님이 위반이 아니라고 판단했습니다"));
        }
    }
}
