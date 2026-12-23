// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Offline classifier turning captured GitHub proposal and issue-event JSON into historical decision
 * evidence. Read-only: it never submits, never opens a round and never attests.
 *
 * <p>Only {@code merged_at} establishes a merge. A proposal carrying {@code merge_commit_sha} with a
 * null {@code merged_at} was closed unmerged. A proposal whose discussion carries a GitVote
 * {@code ## Vote closed} closure is governed by the ballot rule and is excluded here. Every
 * exclusion is a reason-carrying skip, never an exception that ends the batch.
 */
public final class HistoricalDecisionInputs {
    /** GitHub account id of the historical decider. */
    public static final long DECIDER_GITHUB_ID = 51727488L;
    private HistoricalDecisionInputs() { }

    public record Skip(long number, String reason) { }
    public record Result(Optional<HistoricalDecisionEvidence> evidence, Optional<Skip> skipped) {
        static Result decided(HistoricalDecisionEvidence evidence) {
            return new Result(Optional.of(evidence), Optional.empty());
        }
        static Result skip(long number, String reason) {
            return new Result(Optional.empty(), Optional.of(new Skip(number, reason)));
        }
    }
    public record Batch(List<HistoricalDecisionEvidence> decided, List<Skip> skipped) {
        public Batch {
            decided = List.copyOf(decided);
            skipped = List.copyOf(skipped);
        }
    }
    /** Captured per-proposal JSON; completeness and provenance belong to the caller. */
    public record Capture(JsonNode proposal, JsonNode events, JsonNode comments, boolean complete, JsonNode edits) { }

    /** Read-only capture seam so later ledger wiring can supply the existing fetch helper. */
    @FunctionalInterface
    public interface Source {
        Capture capture(long number) throws IOException;
    }

    public static Batch classifyBatch(Iterable<Capture> captures, Instant observedAt) {
        var decided = new ArrayList<HistoricalDecisionEvidence>();
        var skipped = new ArrayList<Skip>();
        for (var capture : captures) {
            Result result;
            try {
                result = classify(capture, observedAt);
            } catch (RuntimeException unexpected) {
                result = Result.skip(0, "malformed_capture");
            }
            result.evidence().ifPresent(decided::add);
            result.skipped().ifPresent(skipped::add);
        }
        return new Batch(decided, skipped);
    }

    public static Batch classifyBatch(Source source, Iterable<Long> numbers, Instant observedAt) {
        var decided = new ArrayList<HistoricalDecisionEvidence>();
        var skipped = new ArrayList<Skip>();
        for (long number : numbers) {
            Result result;
            try {
                result = classify(source.capture(number), observedAt);
            } catch (IOException | RuntimeException unavailable) {
                result = Result.skip(number, "capture_unavailable");
            }
            result.evidence().ifPresent(decided::add);
            result.skipped().ifPresent(skipped::add);
        }
        return new Batch(decided, skipped);
    }

    public static Result classify(Capture capture, Instant observedAt) {
        if (capture == null || capture.proposal() == null || !capture.proposal().isObject())
            return Result.skip(0, "malformed_proposal");
        var proposal = capture.proposal();
        var numberNode = proposal.get("number");
        if (numberNode == null || !numberNode.isIntegralNumber() || !numberNode.canConvertToLong()
                || numberNode.longValue() < 1)
            return Result.skip(0, "malformed_proposal");
        long number = numberNode.longValue();
        if (!capture.complete()) return Result.skip(number, "incomplete_capture");
        var events = capture.events();
        if (events == null || !events.isArray()) return Result.skip(number, "malformed_events");
        // Ballot exclusion needs positive evidence. Absent or non-array comments prove nothing about
        // a GitVote closure, so the capture fails closed instead of being attested. An empty array
        // is a complete capture of a discussion with no comments and stays eligible.
        var comments = capture.comments();
        if (comments == null || !comments.isArray()) return Result.skip(number, "malformed_comments");
        if (gitVoteClosed(comments)) return Result.skip(number, "gitvote_closure");
        if (!editsRetrieved(comments, capture.edits())) return Result.skip(number, "edit_history_unavailable");
        if (!proposal.hasNonNull("state") || !proposal.get("state").isTextual())
            return Result.skip(number, "malformed_proposal");
        if (proposal.get("state").textValue().equals("open")) return Result.skip(number, "still_open");
        if (!proposal.has("merged_at")) return Result.skip(number, "malformed_proposal");

        String mergeCommitSha = proposal.path("merge_commit_sha").isTextual()
                ? proposal.get("merge_commit_sha").textValue() : "";
        HistoricalDecisionEvidence.Outcome outcome;
        Instant decidedAt;
        long eventId;
        if (!proposal.get("merged_at").isNull()) {
            if (!proposal.get("merged_at").isTextual()) return Result.skip(number, "malformed_proposal");
            long mergedById = integral(proposal.path("merged_by").path("id"));
            if (mergedById == 0) return Result.skip(number, "ambiguous_merge_event");
            if (mergedById != DECIDER_GITHUB_ID) return Result.skip(number, "decided_by_other");
            if (!mergeCommitSha.matches("[0-9a-f]{40}")) return Result.skip(number, "missing_merge_commit");
            try {
                decidedAt = Instant.parse(proposal.get("merged_at").textValue());
            } catch (RuntimeException malformed) {
                return Result.skip(number, "malformed_proposal");
            }
            // The merge event actor must agree with both the configured decider and the proposal's
            // own merged_by; a contradiction is ambiguous evidence, never an accepted decision.
            var merged = uniqueMerge(events, decidedAt, mergedById, mergeCommitSha);
            if (merged.isEmpty() || mergedById != DECIDER_GITHUB_ID)
                return Result.skip(number, "ambiguous_merge_event");
            eventId = merged.get();
            outcome = HistoricalDecisionEvidence.Outcome.DECIDED_MERGED;
        } else {
            var closed = uniqueClose(events);
            if (closed.isEmpty()) return Result.skip(number, "ambiguous_close_event");
            var close = closed.get();
            if (close.actorId() != DECIDER_GITHUB_ID) return Result.skip(number, "decided_by_other");
            decidedAt = close.at();
            eventId = close.id();
            outcome = HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED;
            // #198 shape: a merge commit sha may survive on a proposal that was never merged. The
            // captured value is preserved faithfully in the evidence; only merged_at decides the
            // outcome, so carrying the sha never turns a closed-unmerged decision into a merge.
        }
        if (reopenedAfter(events, decidedAt)) return Result.skip(number, "reopened_after_decision");

        String fingerprint;
        try {
            var observation = SourceObservation.parse(proposal, true, observedAt);
            if (observation == null) return Result.skip(number, "missing_observation");
            fingerprint = observation.fingerprint();
        } catch (IOException | RuntimeException invalid) {
            return Result.skip(number, "missing_observation");
        }
        try {
            return Result.decided(HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, number, outcome,
                    decidedAt, DECIDER_GITHUB_ID, eventId, mergeCommitSha, fingerprint));
        } catch (RuntimeException invalid) {
            return Result.skip(number, "invalid_evidence");
        }
    }

    private record Close(long id, long actorId, Instant at) { }

    /**
     * A GitVote closure is only the trusted bot's own closure comment. The author identity follows
     * the existing GitVote table conventions: login {@code git-vote[bot]}, account type {@code Bot}
     * and the numeric id already used by GitVoteTableInputs. A human comment that merely repeats the
     * heading is not a ballot closure, and {@code /count-vote} carries no heading at all.
     */
    private static boolean gitVoteClosed(JsonNode comments) {
        for (var comment : comments) {
            if (!comment.path("body").asText("").startsWith("## Vote closed")) continue;
            var author = comment.path("user");
            if (author.path("login").asText("").equals(GITVOTE_BOT_LOGIN)
                    && author.path("type").asText("").equals("Bot")
                    && integral(author.path("id")) == GITVOTE_BOT_ID)
                return true;
        }
        return false;
    }

    private static boolean editsRetrieved(JsonNode comments, JsonNode edits) {
        for (var comment : comments) {
            if (!CommentEditHistory.edited(comment)) continue;
            var entry = edits == null || !edits.isObject() ? null : edits.get(comment.path("id").asText(""));
            if (entry == null || !entry.path("complete").isBoolean() || !entry.path("complete").booleanValue()) return false;
        }
        return true;
    }

    private static final String GITVOTE_BOT_LOGIN = "git-vote[bot]";
    private static final long GITVOTE_BOT_ID = 106591916L;

    /**
     * Strict identifier reading. GitHub ids and actor ids must be present, integral, representable
     * as a long and positive. A floating-point, string-encoded, overflowing or absent id is not
     * coerced: it returns 0 so the caller treats the capture as ambiguous.
     */
    private static long integral(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) return 0L;
        long value = node.longValue();
        return value > 0 ? value : 0L;
    }

    /** Small allowance for observed one-second timeline skew, with one second of headroom. */
    private static final Duration MERGE_EVENT_TOLERANCE = Duration.ofSeconds(2);

    private static Optional<Long> uniqueMerge(JsonNode events, Instant mergedAt, long actorId, String mergeCommitSha) {
        Long found = null;
        for (var event : events) {
            if (!"merged".equals(event.path("event").asText(""))) continue;
            long id = integral(event.path("id"));
            long actor = integral(event.path("actor").path("id"));
            Instant eventAt = instant(event.path("created_at"));
            var commit = event.path("commit_id");
            boolean commitAgrees = commit.isMissingNode() || commit.isNull()
                    || (commit.isTextual() && commit.textValue().equals(mergeCommitSha));
            if (id == 0 || actor == 0 || actor != actorId || eventAt == null || !commitAgrees
                    || Duration.between(mergedAt, eventAt).abs().compareTo(MERGE_EVENT_TOLERANCE) > 0
                    || found != null)
                return Optional.empty();
            found = id;
        }
        return Optional.ofNullable(found);
    }

    private static Optional<Close> uniqueClose(JsonNode events) {
        Close found = null;
        for (var event : events) {
            if (!"closed".equals(event.path("event").asText(""))) continue;
            long id = integral(event.path("id"));
            long actor = integral(event.path("actor").path("id"));
            Instant at = instant(event.path("created_at"));
            if (id == 0 || actor == 0 || at == null || found != null) return Optional.empty();
            found = new Close(id, actor, at);
        }
        return Optional.ofNullable(found);
    }

    private static boolean reopenedAfter(JsonNode events, Instant decidedAt) {
        for (var event : events) {
            if (!"reopened".equals(event.path("event").asText(""))) continue;
            Instant at = instant(event.path("created_at"));
            if (at == null || !at.isBefore(decidedAt)) return true;
        }
        return false;
    }

    private static Instant instant(JsonNode node) {
        if (!node.isTextual()) return null;
        try {
            return Instant.parse(node.textValue());
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
