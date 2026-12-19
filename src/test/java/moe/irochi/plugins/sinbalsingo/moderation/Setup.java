package moe.irochi.plugins.sinbalsingo.moderation;

import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.ReviewState;

import java.util.List;
import java.util.stream.Collectors;

public final class Setup {

    private Setup() {}

    public static Routing.Config rules(Routing.Action... actions) {
        return new Routing.Config(Policy.rules().stream().map(Policy.Rule::id).collect(Collectors.toSet()), 95, List.of(actions));
    }

    /** Marks the case as posted to guild "g", channel "c" and message "m", where its buttons are accepted. */
    public static ModerationCase sent(CaseStore store, String id) {
        return store.update(id, c -> {
            c.discordGuild = "g";
            c.discordChannel = "c";
            c.discordMessage = "m";
            c.reviewState = ReviewState.SENT;
        });
    }
}
