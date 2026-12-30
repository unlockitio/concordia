package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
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

    public enum CreationStatus { CLOSED, ACTIVE, CANCELLED, INCOMPLETE, INVALID }

    /** {@code votedAt} is empty when the source timestamp is unusable; it is never inferred from the close. */
    public record BindingVote(AttributedVoteInputs.Observation vote, String sourceTimestamp, Optional<Instant> votedAt) {}

    /** Only CLOSED carries a tally: CLOSED with no binding votes is a positively reported zero. */
    public record CreationRound(long creationId, CreationStatus status, OptionalLong closeId,
            List<BindingVote> bindingVotes, String reason) {
        public CreationRound { bindingVotes = List.copyOf(bindingVotes); }
    }

    private static final java.util.regex.Pattern BINDING_HEADING =
            java.util.regex.Pattern.compile("### Binding votes \\((\\d{1,9})\\)");
    private static final java.util.regex.Pattern NON_BINDING_HEADING = java.util.regex.Pattern.compile(
            "(?:### |<summary>\\s*<h3>)?Non-binding votes \\(\\d+\\)(?:</h3>\\s*</summary>)?");
    private static final java.time.format.DateTimeFormatter VOTE_TIME = new java.time.format.DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd H:mm:ss")
            .appendFraction(java.time.temporal.ChronoField.NANO_OF_SECOND, 0, 9, true)
            .appendLiteral(' ').appendOffset("+HH:MM:SS", "+00:00:00")
            .toFormatter(Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT);

    /** Extracts the binding votes of the one round opened by the given trusted GitVote creation comment. */
    public static CreationRound extractCreation(AttributedVoteInputs.Subject subject, long creationId,
            JsonNode comments, JsonNode edits, boolean complete) {
        if (!complete) return without(creationId, CreationStatus.INCOMPLETE, "incomplete_capture");
        if (comments == null || !comments.isArray())
            return without(creationId, CreationStatus.INVALID, "malformed_capture");
        if (!subject.repository().equals(SourceEvidenceCollector.REPO))
            return without(creationId, CreationStatus.INVALID, "unsupported_repository");
        var selection = OpeningPolicySelection.gitVotes(subject.number(), comments, edits,
                subject.kind().equals("milestone"));
        if (selection.route() == OpeningPolicySelection.Route.WAIT)
            return without(creationId, CreationStatus.INVALID, selection.reason());
        var intervals = selection.intervals().stream().filter(row -> row.creationId() == creationId).toList();
        if (intervals.size() != 1) return without(creationId, CreationStatus.INVALID, "unknown_creation");
        var interval = intervals.getFirst();
        if (interval.cancelledAt() != null) return without(creationId, CreationStatus.CANCELLED, "vote_cancelled");
        if (interval.closedAt() == null) return without(creationId, CreationStatus.ACTIVE, "vote_active");
        long closeId = interval.terminatorId().orElseThrow();
        var closes = new ArrayList<JsonNode>();
        for (var comment : comments) if (comment.path("id").longValue() == closeId) closes.add(comment);
        if (closes.size() != 1) return without(creationId, CreationStatus.INVALID, "ambiguous_close");
        var close = closes.getFirst();
        try {
            return new CreationRound(creationId, CreationStatus.CLOSED, OptionalLong.of(close.path("id").longValue()),
                    bindingVotes(subject, close, interval), "");
        } catch (MalformedClose malformed) {
            return without(creationId, CreationStatus.INVALID, malformed.getMessage());
        }
    }

    private static CreationRound without(long creationId, CreationStatus status, String reason) {
        return new CreationRound(creationId, status, OptionalLong.empty(), List.of(), reason);
    }

    private static final class MalformedClose extends Exception {
        MalformedClose(String reason) { super(reason); }
    }

    private static List<BindingVote> bindingVotes(AttributedVoteInputs.Subject subject, JsonNode close,
            OpeningPolicySelection.GitVoteInterval interval) throws MalformedClose {
        enum Section { INTRODUCTION, SUMMARY, BINDING, NON_BINDING }
        var section = Section.INTRODUCTION;
        var summary = new ArrayList<List<String>>();
        var binding = new ArrayList<List<String>>();
        long declared = 0;
        String[] lines = close.path("body").asText().split("\\R");
        if (!lines[0].strip().equals("## Vote closed")) throw new MalformedClose("malformed_close_title");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            var heading = BINDING_HEADING.matcher(line);
            if (line.equals("### Summary") && section == Section.INTRODUCTION) section = Section.SUMMARY;
            else if (heading.matches() && section == Section.SUMMARY) {
                section = Section.BINDING;
                declared = Long.parseLong(heading.group(1));
                if (declared == 0) throw new MalformedClose("inconsistent_binding_count");
            } else if (NON_BINDING_HEADING.matcher(line).matches()
                    && (section == Section.SUMMARY || section == Section.BINDING)) section = Section.NON_BINDING;
            else if (line.startsWith("#")) throw new MalformedClose("unexpected_close_section");
            else if (section == Section.SUMMARY || section == Section.BINDING) {
                if (line.startsWith("|")) (section == Section.SUMMARY ? summary : binding).add(cells(line));
                else if (!line.isEmpty() && !line.equals("<details>") && !line.startsWith("<!--"))
                    throw new MalformedClose("unexpected_close_content");
            }
        }
        if (summary.size() != 3 || !summary.get(0).equals(List.of("In favor", "Against", "Abstain", "Not voted"))
                || !separator(summary.get(1), 4)
                || !summary.get(2).stream().allMatch(count -> count.matches("[0-9]{1,9}")))
            throw new MalformedClose("missing_or_malformed_summary");
        var counts = summary.get(2).stream().map(Long::parseLong).toList();
        if (counts.get(0) + counts.get(1) + counts.get(2) != declared)
            throw new MalformedClose("inconsistent_binding_count");
        if (section != Section.BINDING && binding.isEmpty() && declared == 0) return List.of();
        if (binding.size() != declared + 2 || !binding.get(0).equals(List.of("User", "Vote", "Timestamp"))
                || !separator(binding.get(1), 3)) throw new MalformedClose("malformed_binding_table");
        var votes = new ArrayList<BindingVote>();
        var voters = new HashSet<String>();
        var tally = new EnumMap<AttributedVoteInputs.Choice, Long>(AttributedVoteInputs.Choice.class);
        var evidence = new AttributedVoteInputs.Evidence(close.path("html_url").asText(), close.path("id").asText(),
                subject.sha());
        for (var row : binding.subList(2, binding.size())) {
            if (row.size() != 3 || !row.get(0).startsWith("@")
                    || !AttributedVoteInputs.validLogin(row.get(0).substring(1)))
                throw new MalformedClose("malformed_binding_row");
            String login = row.get(0).substring(1);
            var choice = switch (row.get(1)) {
                case "In favor" -> AttributedVoteInputs.Choice.YES;
                case "Against" -> AttributedVoteInputs.Choice.NO;
                case "Abstain" -> AttributedVoteInputs.Choice.ABSTAIN;
                default -> throw new MalformedClose("malformed_binding_row");
            };
            if (!voters.add(login.toLowerCase(Locale.ROOT))) throw new MalformedClose("duplicate_binding_voter");
            var votedAt = voteTime(row.get(2));
            if (votedAt.isPresent() && (votedAt.get().isBefore(interval.createdAt())
                    || votedAt.get().isAfter(interval.closedAt())))
                throw new MalformedClose("binding_vote_outside_round");
            tally.merge(choice, 1L, Long::sum);
            votes.add(new BindingVote(new AttributedVoteInputs.Observation(login, choice, evidence), row.get(2), votedAt));
        }
        var reported = Map.of(AttributedVoteInputs.Choice.YES, counts.get(0),
                AttributedVoteInputs.Choice.NO, counts.get(1), AttributedVoteInputs.Choice.ABSTAIN, counts.get(2));
        for (var column : reported.entrySet())
            if (!column.getValue().equals(tally.getOrDefault(column.getKey(), 0L)))
                throw new MalformedClose("inconsistent_binding_count");
        return votes;
    }

    private static List<String> cells(String line) throws MalformedClose {
        String[] parts = line.split("\\|", -1);
        if (parts.length < 3 || !parts[parts.length - 1].isBlank()) throw new MalformedClose("malformed_table_row");
        return Arrays.stream(parts, 1, parts.length - 1).map(String::strip).toList();
    }

    private static boolean separator(List<String> cells, int columns) {
        return cells.size() == columns && cells.stream().allMatch(cell -> cell.matches(":?-+:?"));
    }

    private static Optional<Instant> voteTime(String source) {
        try { return Optional.of(java.time.OffsetDateTime.parse(source, VOTE_TIME).toInstant()); }
        catch (java.time.DateTimeException unusable) { return Optional.empty(); }
    }
}
