// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.time.Instant;

/** Administrative classification only; this class grants no opening or voting authority. */
final class CatalogueLifecycle {
    enum Route { BALLOT, WAIT, GITVOTE, HISTORICAL, CLOSED_WITHOUT_VOTE }
    record Disposition(Route route, String reason, String evidenceDigest) { }

    static Disposition classify(HistoricalDecisionInputs.Capture capture, Instant observedAt,
            boolean existingRoundOrDecision) {
        if (existingRoundOrDecision) return pending("existing_round_or_decision_preserved");
        if (capture == null || !capture.complete() || capture.proposal() == null
                || capture.events() == null || !capture.events().isArray()
                || capture.comments() == null || !capture.comments().isArray())
            return pending("incomplete_history");
        var historical=HistoricalDecisionInputs.classify(capture,observedAt);
        if (historical.evidence().isPresent()) return new Disposition(Route.HISTORICAL,"eligible_historical_decision","");
        if (historical.skipped().isPresent() && historical.skipped().get().reason().equals("gitvote_closure"))
            return new Disposition(Route.GITVOTE,"trusted_completed_vote","");
        var proposal=capture.proposal();
        if (proposal.path("state").asText().equals("open")) {
            if (proposal.path("assignees").isArray() && !proposal.path("assignees").isEmpty())
                return new Disposition(Route.BALLOT,"existing_champion_and_open_time_gates_apply","");
            return pending("no_champion_or_incomplete_assignment_evidence");
        }
        if (!proposal.path("state").asText().equals("closed") || !proposal.has("merged_at"))
            return pending("malformed_source_state");
        if (!proposal.path("merged_at").isNull()) return pending("merged_source_requires_decision_evidence");
        if (!proposal.has("assignees") || !proposal.path("assignees").isArray())
            return pending("assignment_history_unknown");
        if (!proposal.path("assignees").isEmpty()) return pending("champion_history_requires_vote_reconciliation");
        if (!proposal.has("created_at")) return pending("assignment_history_unknown");
        try {
            if (Instant.parse(proposal.path("created_at").asText()).isAfter(observedAt))
                return pending("assignment_history_unknown");
        } catch (RuntimeException invalid) { return pending("assignment_history_unknown"); }
        boolean closed=false;
        String closureProof="";
        for (var event:capture.events()) {
            String kind=event.path("event").asText();
            if ((kind.equals("labeled") || kind.equals("unlabeled"))
                    && event.path("label").path("name").asText().equalsIgnoreCase("vote"))
                return pending("voting_label_history_requires_reconciliation");
            if (kind.equals("comment_deleted") || kind.equals("comment_edited"))
                return pending("comment_history_unknown");
            if (kind.equals("assigned") || kind.equals("unassigned") || kind.equals("reopened"))
                return pending("champion_or_reopen_history_requires_reconciliation");
            if (kind.equals("closed")) {
                if (closed) return pending("ambiguous_close_history");
                var id=event.path("id");
                var actor=event.path("actor").path("id");
                if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue()<1
                        || !actor.isIntegralNumber() || !actor.canConvertToLong() || actor.longValue()<1)
                    return pending("close_history_unknown");
                try {
                    if (Instant.parse(event.path("created_at").asText()).isAfter(observedAt))
                        return pending("close_history_unknown");
                } catch (RuntimeException invalid) { return pending("close_history_unknown"); }
                closureProof=id.longValue()+"|"+actor.longValue()+"|"+Instant.parse(event.path("created_at").asText());
                closed=true;
            }
        }
        if (!closed) return pending("close_history_unknown");
        for (var comment:capture.comments()) {
            if (!comment.has("body") || !comment.path("body").isTextual()) return pending("comment_history_unknown");
            if (comment.path("deleted").asBoolean(false) || !comment.hasNonNull("created_at")
                    || !comment.hasNonNull("updated_at")) return pending("comment_history_unknown");
            try {
                if (!Instant.parse(comment.path("created_at").asText()).equals(
                        Instant.parse(comment.path("updated_at").asText()))) return pending("edited_comment_history_unknown");
            } catch (RuntimeException invalid) { return pending("comment_history_unknown"); }
            String body=comment.path("body").asText();
            if (SourceEvidence.voteCommand(body) || body.contains("## Vote"))
                return pending("voting_history_requires_reconciliation");
        }
        String digest=SourceObservation.hash("closed-without-vote/v1|"+proposal.path("number").asLong()
                +"|"+Instant.parse(proposal.path("created_at").asText())+"|"+closureProof
                +"|complete=true|assigned=false|voting_history=false");
        return new Disposition(Route.CLOSED_WITHOUT_VOTE,"closed without vote",digest);
    }

    @FunctionalInterface interface Writer { void record(long number,String digest)throws java.io.IOException; }

    static IntakeBatchOutcome.SkipReason route(long number, SourceObservation stored,
            HistoricalDecisionInputs.Capture capture, Instant observedAt,
            boolean existing, Writer writer) throws java.io.IOException {
        if(stored==null || !stored.state().equals("closed")) return null;
        if(capture!=null && capture.complete()) {
            var current=SourceObservation.parse(capture.proposal(),true,observedAt);
            if(current==null || !HistoricalDecisionReplay.canonicallyEqual(current,stored))
                return IntakeBatchOutcome.SkipReason.LIFECYCLE_PENDING;
        }
        // Every GitVote opens its own round, so an earlier round never hides a later vote. Opening
        // selection decides from the same evidence.
        if(!OpeningPolicySelection.classify(number,capture).intervals().isEmpty()) return null;
        var disposition=classify(capture,observedAt,existing);
        if(disposition.route()==Route.CLOSED_WITHOUT_VOTE) {
            writer.record(number,SourceObservation.hash("catalogue-admin-proof/v1|"+stored.fingerprint()
                    +"|"+disposition.evidenceDigest()));
            return IntakeBatchOutcome.SkipReason.CLOSED_WITHOUT_VOTE;
        }
        return disposition.route()==Route.WAIT?IntakeBatchOutcome.SkipReason.LIFECYCLE_PENDING:null;
    }

    private static Disposition pending(String reason) { return new Disposition(Route.WAIT,reason,""); }
}
