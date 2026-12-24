package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;

/** Read-only opening classification, independent of historical decision eligibility. */
final class OpeningPolicySelection {
    enum Route { BALLOT, HISTORICAL, NO_OPEN, WAIT }
    record Proof(long number, String head, String proposalDigest, String eventsDigest,
                 String commentsDigest, String editsDigest) {
        Proof {
            if (number < 1 || head == null || !head.matches("[0-9a-f]{40}")
                    || !digest(proposalDigest) || !digest(eventsDigest) || !digest(commentsDigest)
                    || !digest(editsDigest))
                throw new IllegalArgumentException("incomplete opening proof");
        }
        boolean matches(Proof other) { return equals(other); }
        private static boolean digest(String value) {
            return value != null && value.matches("[0-9a-f]{64}");
        }
    }
    record Selection(Route route, String reason, Proof proof, long revoteCreation) {
        Selection(Route route, String reason, Proof proof) { this(route, reason, proof, 0L); }
    }
    static final String ACTIONS_BOT_LOGIN = "github-actions[bot]";
    static final long ACTIONS_BOT_ID = 41898282L;

    private final HistoricalDecisionInputs.Source source;
    private final java.util.Set<Long> allowlist;

    OpeningPolicySelection(HistoricalDecisionInputs.Source source, java.util.Set<Long> allowlist) {
        this.source = java.util.Objects.requireNonNull(source);
        this.allowlist = allowlist == null ? null : java.util.Set.copyOf(allowlist);
    }

    Selection selectCaptured(long number) throws java.io.IOException {
        var capture=source.capture(number);
        if(capture==null||!capture.complete())throw new java.io.IOException("opening capture unavailable or incomplete");
        var selection=classify(number,capture);
        if(selection.route()==Route.HISTORICAL&&allowlist!=null&&!allowlist.contains(number))
            return waitFor("historical_selection_not_approved");
        return selection;
    }

    Selection select(long number) {
        try {
            var selection = selectCaptured(number);
            return selection;
        } catch (java.io.IOException | RuntimeException unavailable) {
            return waitFor("opening_capture_unavailable");
        }
    }

    static Selection classify(long number, HistoricalDecisionInputs.Capture capture) {
        if (capture == null || !capture.complete()) return waitFor("incomplete_capture");
        var proposal = capture.proposal();
        var events = capture.events();
        var comments = capture.comments();
        var edits = capture.edits();
        if (proposal == null || !proposal.isObject() || proposal.path("number").asLong() != number
                || events == null || !events.isArray() || comments == null || !comments.isArray())
            return waitFor("malformed_capture");
        String state = proposal.path("state").asText("");
        Instant merged = timestamp(proposal.path("merged_at"));
        if (!proposal.has("merged_at") || (!proposal.path("merged_at").isNull() && merged == null)
                || !(state.equals("open") || state.equals("closed"))
                || (state.equals("open") && merged != null)) return waitFor("contradictory_source");
        if (state.equals("closed") && merged == null)
            return new Selection(Route.NO_OPEN, "closed_unmerged", null);
        var ids = new HashSet<Long>();
        boolean vote = false;
        boolean commandPresent = false;
        for (var comment : comments) {
            var id = comment.path("id");
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0
                    || !ids.add(id.longValue())) return waitFor("invalid_comment_identity");
            String body = comment.path("body").asText("");
            if (SourceEvidence.voteCommand(body)) commandPresent = true;
            boolean creation = body.startsWith("## Vote created");
            boolean closure = body.startsWith("## Vote closed");
            boolean cancellation = body.startsWith("## Vote cancelled");
            Instant created = timestamp(comment.path("created_at"));
            Instant updated = timestamp(comment.path("updated_at"));
            if (created == null || updated == null) return waitFor("mutable_comment_evidence");
            if (!created.equals(updated)) {
                String edited = editedCommentVerdict(comment, body, edits);
                if (edited != null) return waitFor(edited);
            }
            String commentSubject = comment.path("issue_url").asText("");
            if (!commentSubject.equals("https://api.github.com/repos/" + SourceEvidenceCollector.REPO
                    + "/issues/" + number)) return waitFor("wrong_comment_subject");
            if (!creation && !closure && !cancellation) continue;
            var actor = comment.path("user");
            if (closure && !body.contains("**passed**") && !body.contains("**failed**")
                    && !body.toLowerCase(java.util.Locale.ROOT).contains("not pass"))
                return waitFor("incomplete_vote_closure");
            if (!actor.path("login").asText("").equals("git-vote[bot]")
                    || !actor.path("type").asText("").equals("Bot")
                    || !actor.path("id").isIntegralNumber()
                    || actor.path("id").asLong() != 106591916L)
                return waitFor("untrusted_gitvote");
            String html = comment.path("html_url").asText("");
            String suffix = "/" + number + "#issuecomment-" + id.longValue();
            String repository = "https://github.com/" + SourceEvidenceCollector.REPO;
            if (!html.equals(repository + "/issues" + suffix)
                    && !html.equals(repository + "/pull" + suffix))
                return waitFor("wrong_gitvote_comment_url");
            if (creation && !body.contains("(#" + number + ")")) return waitFor("missing_vote_interval");
            vote = true;
        }
        if (commandPresent && !vote) return waitFor("unresolved_vote_command");
        long revoteCreation = 0L;
        Instant firstCreation = null;
        JsonNode latestTerminator = null;
        if (vote) {
            var timeline = new ArrayList<JsonNode>();
            for (var comment : comments) {
                String body = comment.path("body").asText("");
                if (voteEvidence(body)) timeline.add(comment);
            }
            timeline.sort(Comparator.comparing((JsonNode c) -> timestamp(c.path("created_at")))
                    .thenComparingLong(c -> c.path("id").longValue()));
            var intervals = new ArrayList<JsonNode[]>();
            JsonNode[] current = null;
            for (var comment : timeline) {
                String body = comment.path("body").asText("");
                Instant at = timestamp(comment.path("created_at"));
                if (body.startsWith("## Vote created")) {
                    if (current == null || current[1] != null) return waitFor("ambiguous_vote_trigger");
                    Instant triggerAt = timestamp(current[0].path("created_at"));
                    if (at.isBefore(triggerAt)
                            || java.time.Duration.between(triggerAt, at).compareTo(java.time.Duration.ofMinutes(5)) > 0)
                        return waitFor("incoherent_vote_interval");
                    current[1] = comment;
                } else if (body.startsWith("## Vote closed") || body.startsWith("## Vote cancelled")) {
                    if (current == null || current[1] == null || current[2] != null)
                        return waitFor("incoherent_vote_interval");
                    current[2] = comment;
                } else {
                    if (current != null && current[1] == null) return waitFor("ambiguous_vote_trigger");
                    if (current != null && current[2] == null) return waitFor("ambiguous_gitvote_interval");
                    current = new JsonNode[3];
                    current[0] = comment;
                    intervals.add(current);
                }
            }
            for (int i = 0; i < intervals.size() - 1; i++)
                if (!failedClosure(intervals.get(i)[2]) && !cancelled(intervals.get(i)[2]))
                    return waitFor("ambiguous_gitvote_interval");
            var last = intervals.getLast();
            if (last[1] == null) return waitFor("ambiguous_vote_trigger");
            firstCreation = timestamp(intervals.getFirst()[1].path("created_at"));
            if (intervals.size() > 1) revoteCreation = last[1].path("id").longValue();
            latestTerminator = last[2];
        }
        var eventIds = new HashSet<Long>();
        var ordered = new ArrayList<JsonNode>();
        for (var event : events) {
            String kind = event.path("event").asText("");
            var eventId = event.path("id");
            if (!eventId.isIntegralNumber() || !eventId.canConvertToLong() || eventId.longValue() <= 0
                    || !eventIds.add(eventId.longValue()) || timestamp(event.path("created_at")) == null) return waitFor("invalid_event_evidence");
            if (kind.isEmpty() || kind.equals("comment_deleted"))
                return waitFor("ambiguous_event_history");
            if ((kind.equals("labeled") || kind.equals("unlabeled"))
                    && event.path("label").path("name").asText("").equalsIgnoreCase("vote")
                    && !vote) return waitFor("unresolved_vote_history");
            ordered.add(event);
        }
        Instant cutoff = firstCreation != null ? firstCreation : merged != null ? merged : Instant.MAX;
        if (!automaticReopensOnly(ordered, cutoff, merged)) return waitFor("ambiguous_event_history");
        if (vote && state.equals("open") && latestTerminator != null)
            return new Selection(Route.NO_OPEN, cancelled(latestTerminator) ? "open_vote_cancelled" : "open_vote_closed", null);
        if (vote) return new Selection(Route.BALLOT, "trusted_gitvote", null, revoteCreation);
        if (state.equals("open")) return new Selection(Route.NO_OPEN, "open_without_gitvote", null);
        String head = proposal.path("head").path("sha").asText("");
        if (!head.matches("[0-9a-f]{40}")) return waitFor("missing_source_head");
        return new Selection(Route.HISTORICAL, "complete_gitvote_absence",
                new Proof(number, head, SourceObservation.hash(proposal.toString()),
                        SourceObservation.hash(events.toString()), SourceObservation.hash(comments.toString()),
                        SourceObservation.hash(edits == null ? "{}" : edits.toString())));
    }

    private static String editedCommentVerdict(JsonNode comment, String body, JsonNode edits) {
        var actor = comment.path("user");
        if (actor.path("login").asText("").equals("git-vote[bot]")
                || (actor.path("id").isIntegralNumber() && actor.path("id").asLong() == 106591916L))
            return "edited_gitvote_comment";
        if (voteEvidence(body)) return "edited_vote_evidence";
        var history = edits == null || !edits.isObject() ? null : edits.get(comment.path("id").asText(""));
        if (history == null || !history.path("complete").isBoolean() || !history.path("complete").booleanValue())
            return "edit_history_unavailable";
        var bodies = history.path("bodies");
        if (!bodies.isArray() || bodies.size() < 2 || !bodies.get(0).isTextual()
                || !normalized(bodies.get(0).textValue()).equals(normalized(body)))
            return "edit_history_inconsistent";
        for (var revision : bodies) {
            if (!revision.isTextual()) return "edit_history_inconsistent";
            if (voteEvidence(revision.textValue())) return "edited_vote_evidence";
        }
        return null;
    }

    private static boolean failedClosure(JsonNode closure) {
        if (closure == null) return false;
        String body = closure.path("body").asText("");
        return !body.contains("**passed**")
                && (body.contains("**failed**") || body.toLowerCase(java.util.Locale.ROOT).contains("not pass"));
    }

    private static boolean cancelled(JsonNode terminator) {
        return terminator != null && terminator.path("body").asText("").startsWith("## Vote cancelled");
    }

    static boolean automaticReopensOnly(java.util.List<JsonNode> events, Instant cutoff, Instant merged) {
        var lifecycle = new ArrayList<JsonNode>();
        for (var event : events) {
            String kind = event.path("event").asText("");
            if (kind.equals("closed") && merged != null && merged.equals(timestamp(event.path("created_at")))) continue;
            if (kind.equals("closed") || kind.equals("reopened")) lifecycle.add(event);
        }
        lifecycle.sort(Comparator.comparing((JsonNode e) -> timestamp(e.path("created_at")))
                .thenComparingLong(e -> e.path("id").longValue()));
        for (int i = 0; i < lifecycle.size(); i++) {
            var event = lifecycle.get(i);
            boolean reopen = event.path("event").asText("").equals("reopened");
            if (!reopen && !automaticClose(event)) continue;
            var close = reopen ? (i == 0 ? null : lifecycle.get(i - 1)) : event;
            var reopened = reopen ? event : (i + 1 < lifecycle.size() ? lifecycle.get(i + 1) : null);
            if (close == null || reopened == null || !automaticClose(close)
                    || !reopened.path("event").asText("").equals("reopened")
                    || !timestamp(reopened.path("created_at")).isBefore(cutoff)) return false;
        }
        return true;
    }

    private static boolean automaticClose(JsonNode event) {
        var actor = event.path("actor");
        return event.path("event").asText("").equals("closed")
                && actor.path("login").asText("").equals(ACTIONS_BOT_LOGIN)
                && actor.path("type").asText("").equals("Bot")
                && actor.path("id").isIntegralNumber() && actor.path("id").asLong() == ACTIONS_BOT_ID;
    }

    private static boolean voteEvidence(String body) {
        return SourceEvidence.voteCommand(body) || body.startsWith("## Vote created") || body.startsWith("## Vote closed")
                || body.startsWith("## Vote cancelled");
    }

    private static String normalized(String body) { return body.replace("\r\n", "\n"); }

    private static Selection waitFor(String reason) { return new Selection(Route.WAIT, reason, null); }
    private static Instant timestamp(JsonNode value) {
        if (!value.isTextual()) return null;
        try { return Instant.parse(value.textValue()); }
        catch (RuntimeException invalid) { return null; }
    }
}
