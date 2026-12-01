package org.concordia.babycdf;

import java.io.IOException;
import java.time.Instant;
import java.util.*;

/**
 * Stage 4 callable delegated-vote action, not an automatic voting worker.
 * Source capture provenance and restart recovery belong to the caller.
 * Stage 5 Intake scheduling and the full automatic path are not implemented here.
 * Supply only captured participating choices; absence never becomes abstention.
 */
public final class DelegatedVoteService {
    public record Governor(String cid, String opener, Set<String> permanent, Set<String> alternates) {}
    public record Consent(String cid, String opener, String voter, String authorizedDelegate, String governorCid,
                          String digest, List<DelegatedIdentityConfig.Identity> identities, Instant validFrom, Instant expiresAt) {}
    public record Authorization(String cid, String opener, String authorizedDelegate, String governorCid, String digest,
                                List<DelegatedIdentityConfig.Identity> identities, List<String> consentCids,
                                Instant validFrom, Instant expiresAt) {}
    public record Proposal(String cid, String opener, String roundId, String actionCid, Instant closesAt,
                           Set<String> members, AttributedVoteInputs.Subject subject) {}
    public record Ballot(String cid, String opener, String voter, String roundId, String actionCid,
                         Instant closesAt, AttributedVoteInputs.Choice choice) {}
    public record Receipt(String cid, String opener, String voter, String authorizedDelegate, String governorCid,
                          String proposalCid, String digest, String roundId, String ballotCid, AttributedVoteInputs.Choice choice,
                          AttributedVoteInputs.Evidence evidence) {}
    public record Snapshot(Instant now, Governor governor, Authorization authorization, List<Consent> consents,
                           Proposal proposal, List<Ballot> ballots, List<Receipt> receipts) {}
    public interface Ledger {
        Snapshot read(String authorizationCid, String proposalCid) throws IOException;
        void cast(String delegate, String authorizationCid, String consentCid, String proposalCid,
                  String ballotCid, AttributedVoteInputs.Ballot vote) throws IOException;
    }
    public enum Status { RECORDED, ALREADY_RECORDED, NO_PARTICIPANTS, BLOCKED, UNCERTAIN }
    public record Outcome(Status status, List<String> recordedVoters, String reason) {
        public Outcome { recordedVoters = List.copyOf(recordedVoters); }
    }
    private final Ledger ledger;
    private boolean uncertain;
    private List<Object> uncertainIdentity;
    public DelegatedVoteService(Ledger ledger) { this.ledger = Objects.requireNonNull(ledger); }

    public synchronized Outcome record(String delegate, String authorizationCid, String proposalCid,
                          DelegatedIdentityConfig config, GitVoteTableInputs.RoundInputs round) {
        var completed = new ArrayList<String>();
        try {
            var inputs = round.inputs();
            var snapshot = ledger.read(authorizationCid, proposalCid);
            validate(delegate, authorizationCid, proposalCid, config, round, snapshot);
            if (uncertain && !inputs.ballots().stream().anyMatch(v -> identity(authorizationCid, proposalCid, inputs, v).equals(uncertainIdentity)))
                return new Outcome(Status.UNCERTAIN, completed, "outstanding uncertain vote requires reconciliation");
            if (inputs.ballots().isEmpty()) return new Outcome(Status.NO_PARTICIPANTS, completed, "");
            // Check every participant before any write, including existing receipt conflicts.
            for (var vote : inputs.ballots()) reconcile(snapshot, vote);
            boolean submitted = false;
            for (var vote : inputs.ballots()) {
                snapshot = ledger.read(authorizationCid, proposalCid);
                validate(delegate, authorizationCid, proposalCid, config, round, snapshot);
                if (reconcile(snapshot, vote)) {
                    if (identity(authorizationCid, proposalCid, inputs, vote).equals(uncertainIdentity)) {
                        uncertain = false;
                        uncertainIdentity = null;
                    }
                    completed.add(vote.party()); continue;
                }
                if (uncertain) return new Outcome(Status.UNCERTAIN, completed, "read-only reconciliation required; no resubmission");
                var consent = snapshot.consents().stream().filter(c -> c.voter().equals(vote.party())).findFirst().orElseThrow();
                var ballot = ballot(snapshot, vote.party());
                uncertain = true;
                uncertainIdentity = identity(authorizationCid, proposalCid, inputs, vote);
                try {
                    ledger.cast(delegate, authorizationCid, consent.cid(), proposalCid, ballot.cid(), vote);
                } catch (IOException | RuntimeException failure) {
                    return new Outcome(Status.UNCERTAIN, completed, "submission outcome uncertain: " + failure.getMessage());
                }
                snapshot = ledger.read(authorizationCid, proposalCid);
                validate(delegate, authorizationCid, proposalCid, config, round, snapshot);
                if (!reconcile(snapshot, vote)) return new Outcome(Status.UNCERTAIN, completed, "submission lacks matching durable receipt");
                uncertain = false;
                submitted = true;
                completed.add(vote.party());
            }
            uncertain = false;
            return new Outcome(submitted ? Status.RECORDED : Status.ALREADY_RECORDED, completed, "");
        } catch (IOException | RuntimeException failure) {
            return new Outcome(uncertain ? Status.UNCERTAIN : Status.BLOCKED, completed, failure.getMessage());
        }
    }
    private static List<Object> identity(String authorization, String proposal, AttributedVoteInputs.Result input, AttributedVoteInputs.Ballot vote) {
        return List.of(authorization, proposal, input.subject(), vote);
    }
    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
    private static boolean sameIdentities(List<DelegatedIdentityConfig.Identity> a, List<DelegatedIdentityConfig.Identity> b) {
        return a.size() == 7 && b.size() == 7 && new HashSet<>(a).equals(new HashSet<>(b));
    }
    private static void validate(String delegate, String authorizationCid, String proposalCid,
                                 DelegatedIdentityConfig config, GitVoteTableInputs.RoundInputs round, Snapshot s) {
        var a = Objects.requireNonNull(s.authorization(), "active authorization missing");
        var g = Objects.requireNonNull(s.governor(), "governor missing");
        var p = Objects.requireNonNull(s.proposal(), "proposal missing");
        var input = round.inputs();
        require(config.electorateCheck() == DelegatedIdentityConfig.ElectorateCheck.MATCHED, "pending electorate check");
        require(g.permanent().size() == 5 && g.alternates().size() == 2 && Collections.disjoint(g.permanent(), g.alternates()), "invalid governor electorate");
        var electorate = new HashSet<>(g.permanent()); electorate.addAll(g.alternates());
        config.validateElectorate(electorate);
        String opener = g.opener();
        require(a.cid().equals(authorizationCid) && a.opener().equals(opener) && a.authorizedDelegate().equals(delegate)
                && !config.expectedGovernorCid().isBlank() && g.cid().equals(config.expectedGovernorCid())
                && a.governorCid().equals(g.cid()) && a.digest().equals(config.digest())
                && sameIdentities(a.identities(), config.identities()), "authorization binding mismatch");
        validity(s.now(), a.validFrom(), a.expiresAt());
        require(a.consentCids().size() == 7 && new HashSet<>(a.consentCids()).size() == 7 && s.consents().size() == 7, "seven active consents required");
        var voters = new HashSet<String>(); var cids = new HashSet<String>();
        for (var c : s.consents()) {
            validity(s.now(), c.validFrom(), c.expiresAt());
            require(c.opener().equals(opener) && c.authorizedDelegate().equals(a.authorizedDelegate()) && c.governorCid().equals(g.cid())
                    && c.digest().equals(a.digest()) && sameIdentities(c.identities(), config.identities())
                    && voters.add(c.voter()) && cids.add(c.cid()), "consent binding mismatch");
        }
        require(voters.equals(electorate) && cids.equals(new HashSet<>(a.consentCids())), "consent electorate mismatch");
        require(p.cid().equals(proposalCid) && p.opener().equals(opener) && p.roundId().equals(round.roundId())
                && p.members().equals(g.permanent()) && input.subject().equals(p.subject()), "proposal binding mismatch");
        require(s.now().isBefore(p.closesAt()), "voting closed");
        require(input.routing() != AttributedVoteInputs.Routing.INVALID
                && (input.routing() == AttributedVoteInputs.Routing.PRESENT) == !input.ballots().isEmpty(), "invalid subject routing");
        var seen = new HashSet<String>();
        for (var vote : input.ballots()) {
            require(vote.subject().equals(input.subject()) && vote.choice() != null && seen.add(vote.party())
                    && p.members().contains(vote.party()) && config.partyForHandle(vote.handle()).orElse("").equals(vote.party()), "invalid participant");
            evidence(input.subject(), vote.evidence());
            ballot(s, vote.party());
        }
    }
    private static void validity(Instant now, Instant validFrom, Instant expiresAt) {
        require(validFrom.isBefore(expiresAt) && !now.isBefore(validFrom) && now.isBefore(expiresAt),
                "delegation outside configured validity");
    }
    static void evidence(AttributedVoteInputs.Subject subject, AttributedVoteInputs.Evidence evidence) {
        require(subject.sha().isEmpty() || subject.sha().matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}"), "invalid subject SHA");
        require(subject.sha().equals(evidence.sha()) && evidence.commentOrVoteId().matches("[1-9][0-9]*"), "invalid evidence SHA or comment ID");
        String base = "https://github.com/" + subject.repository();
        String suffix = subject.number() + "#issuecomment-" + evidence.commentOrVoteId();
        require(evidence.url().equals(base + "/issues/" + suffix)
                || (subject.kind().equals("proposal") && evidence.url().equals(base + "/pull/" + suffix)), "evidence URL subject mismatch");
    }
    private static Ballot ballot(Snapshot s, String voter) {
        var matches = s.ballots().stream().filter(b -> b.voter().equals(voter)).toList();
        require(matches.size() == 1, "exactly one ballot required");
        var b = matches.getFirst(); var p = s.proposal();
        require(b.opener().equals(p.opener()) && b.roundId().equals(p.roundId()) && b.actionCid().equals(p.actionCid())
                && b.closesAt().equals(p.closesAt()), "ballot topic owner or round mismatch");
        return b;
    }
    private static boolean reconcile(Snapshot s, AttributedVoteInputs.Ballot vote) {
        var a = s.authorization(); var p = s.proposal(); var b = ballot(s, vote.party());
        var receipts = s.receipts().stream().filter(r -> r.roundId().equals(p.roundId()) && r.voter().equals(vote.party())).toList();
        require(receipts.size() <= 1, "duplicate durable receipts");
        if (receipts.isEmpty()) { require(b.choice() == null, "cast ballot without matching receipt"); return false; }
        var r = receipts.getFirst();
        require(r.opener().equals(a.opener()) && r.authorizedDelegate().equals(a.authorizedDelegate())
                && r.governorCid().equals(a.governorCid()) && r.proposalCid().equals(p.cid()) && r.digest().equals(a.digest())
                && r.ballotCid().equals(b.cid()) && r.choice() == vote.choice() && b.choice() == vote.choice()
                && r.evidence().equals(vote.evidence()), "durable receipt conflict");
        return true;
    }
}
