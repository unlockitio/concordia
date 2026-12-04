package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Offline adapter for the captured GitVote binding-votes table. */
public final class GitVoteTableInputs {
    private GitVoteTableInputs() {}
    public record RoundInputs(String roundId, AttributedVoteInputs.Result inputs) {}
    public static RoundInputs extractRound(AttributedVoteInputs.Subject subject, String runContext,
            DelegatedIdentityConfig config, String requestedRound, SourceEvidenceCollector.Batch batch,
            JsonNode comments, boolean complete) {
        var matching = batch.entries().stream().filter(entry -> entry.roundId().equals(requestedRound)
                && entry.repo().equals(subject.repository()) && entry.number() == subject.number()).toList();
        if (matching.size() != 1 || !complete || comments == null || !comments.isArray())
            return new RoundInputs(requestedRound, invalid(subject, runContext, config));
        Object raw = matching.getFirst().payload().get("result");
        if (!(raw instanceof List<?> result) || result.size() != 8 || !(result.get(7) instanceof Number id)
                || id.longValue() <= 0 || !("passed".equals(result.getFirst()) || "failed".equals(result.getFirst())))
            return new RoundInputs(requestedRound, invalid(subject, runContext, config));
        var selected = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        for (var comment : comments) if (comment.path("id").asLong() == id.longValue()) selected.add(comment);
        if (selected.size() != 1) return new RoundInputs(requestedRound, invalid(subject, runContext, config));
        var selectedComment = selected.get(0);
        var producer = selectedComment.path("user");
        if (!selectedComment.path("body").asText().startsWith("## Vote closed")
                || !producer.path("login").asText().equals("git-vote[bot]")
                || !producer.path("type").asText().equals("Bot")
                || producer.path("id").asLong() != 106591916L)
            return new RoundInputs(requestedRound, invalid(subject, runContext, config));
        return new RoundInputs(requestedRound, extract(subject, runContext, config, selected, true));
    }
    public static AttributedVoteInputs.Result extract(AttributedVoteInputs.Subject subject, String runContext,
            DelegatedIdentityConfig config, JsonNode comments, boolean complete) {
        if (!complete || comments == null || !comments.isArray())
            return AttributedVoteInputs.prepare(subject, runContext, config, true, false, List.of());
        var votes = new ArrayList<AttributedVoteInputs.Observation>();
        boolean present = false;
        int closes = 0;
        for (var comment : comments) {
            String body = comment.path("body").asText();
            if (!body.startsWith("## Vote created") && !body.startsWith("## Vote closed")) continue;
            present = true;
            var author = comment.path("user");
            if (!author.path("login").asText().equals("git-vote[bot]")
                    || !author.path("type").asText().equals("Bot") || author.path("id").asLong() != 106591916L)
                return invalid(subject, runContext, config);
            if (!body.startsWith("## Vote closed")) continue;
            if (++closes > 1 || comment.path("id").asLong() <= 0 || !comment.path("html_url").isTextual())
                return invalid(subject, runContext, config);
            String expectedUrl = "https://github.com/" + subject.repository() + "/issues/" + subject.number()
                    + "#issuecomment-" + comment.path("id").asText();
            String proposalUrl = "https://github.com/" + subject.repository() + "/pull/" + subject.number()
                    + "#issuecomment-" + comment.path("id").asText();
            String actualUrl = comment.path("html_url").asText();
            if (!actualUrl.equals(expectedUrl) && !(subject.kind().equals("proposal") && actualUrl.equals(proposalUrl)))
                return invalid(subject, runContext, config);
            int start = body.indexOf("### Binding votes (");
            if (start < 0) return invalid(subject, runContext, config);
            String table = body.substring(start);
            var count = java.util.regex.Pattern.compile("^### Binding votes \\((\\d+)\\)").matcher(table);
            if (!count.find()) return invalid(subject, runContext, config);
            int expected;
            try { expected = Integer.parseInt(count.group(1)); }
            catch (NumberFormatException malformed) { return invalid(subject, runContext, config); }
            boolean header = false;
            for (String line : table.split("\\R")) {
                if (!line.strip().startsWith("|")) continue;
                String[] cells = line.split("\\|", -1);
                if (cells.length != 5) return invalid(subject, runContext, config);
                String handle = cells[1].strip();
                String choice = cells[2].strip();
                if (handle.equals("User") && choice.equals("Vote")) { header = true; continue; }
                if (handle.matches("[-: ]+") && choice.matches("[-: ]+")) continue;
                // Exactly one leading marker, then a syntactically valid GitHub login. A row like
                // "@@h1" or "@h1 extra" is a malformed capture and fails the whole round closed;
                // it must not reach attribution and be mistaken for an outside voter.
                if (!header || !handle.startsWith("@") || handle.length() == 1
                        || !AttributedVoteInputs.validLogin(handle.substring(1)))
                    return invalid(subject, runContext, config);
                AttributedVoteInputs.Choice parsed = switch (choice) {
                    case "In favor" -> AttributedVoteInputs.Choice.YES;
                    case "Against" -> AttributedVoteInputs.Choice.NO;
                    case "Abstain" -> AttributedVoteInputs.Choice.ABSTAIN;
                    default -> null;
                };
                if (parsed == null) return invalid(subject, runContext, config);
                votes.add(new AttributedVoteInputs.Observation(handle.substring(1), parsed,
                        new AttributedVoteInputs.Evidence(comment.path("html_url").asText(),
                                comment.path("id").asText(), subject.sha())));
            }
            if (!header || votes.size() != expected) return invalid(subject, runContext, config);
        }
        return AttributedVoteInputs.prepare(subject, runContext, config, present, true, votes);
    }
    private static AttributedVoteInputs.Result invalid(AttributedVoteInputs.Subject subject, String context,
            DelegatedIdentityConfig config) {
        return AttributedVoteInputs.prepare(subject, context, config, true, false, List.of());
    }
}
