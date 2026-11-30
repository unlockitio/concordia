package org.concordia.babycdf;

import java.util.*;

/** Pure intake seam for already-attributed GitHub votes, not a source verifier or submitter. */
public final class AttributedVoteInputs {
    private AttributedVoteInputs() {}
    public enum Choice { YES, NO, ABSTAIN }
    public enum Routing { NONE, PRESENT, INVALID }
    public record Subject(String repository, long number, String kind, String sha) {
        public Subject {
            Objects.requireNonNull(repository);
            Objects.requireNonNull(sha);
            if (repository.isBlank() || number <= 0 || !("proposal".equals(kind) || "milestone".equals(kind)))
                throw new IllegalArgumentException("invalid subject");
        }
    }
    public record Evidence(String url, String commentOrVoteId, String sha) {
        public Evidence {
            if (url == null || url.isBlank() || commentOrVoteId == null || commentOrVoteId.isBlank() || sha == null)
                throw new IllegalArgumentException("durable source reference required");
        }
    }
    public record Observation(String authorLogin, Choice choice, Evidence evidence) {}
    public record Ballot(Subject subject, String handle, String party, Choice choice, Evidence evidence) {}
    public record Result(Subject subject, String suppliedRunContext, Routing routing, List<Ballot> ballots,
                         Set<String> absentHandles, String reason) {
        public Result {
            ballots = List.copyOf(ballots);
            absentHandles = Set.copyOf(absentHandles);
        }
    }
    public static Result prepare(Subject subject, String suppliedRunContext, DelegatedIdentityConfig config,
                                 boolean votesPresent, boolean sourceComplete, List<Observation> observations) {
        Objects.requireNonNull(subject);
        Objects.requireNonNull(suppliedRunContext);
        Objects.requireNonNull(config);
        Objects.requireNonNull(observations);
        if (!sourceComplete || (!votesPresent && !observations.isEmpty()))
            return invalid(subject, suppliedRunContext, "incomplete or inconsistent source");
        var absent = new TreeSet<String>();
        config.identities().forEach(identity -> absent.add(identity.handle()));
        if (!votesPresent) return new Result(subject, suppliedRunContext, Routing.NONE, List.of(), absent, "");
        if (observations.isEmpty()) return invalid(subject, suppliedRunContext, "present votes lack attributable choices");
        var ballots = new ArrayList<Ballot>();
        var seen = new HashSet<String>();
        for (var observation : observations) {
            if (observation == null || observation.authorLogin() == null || observation.authorLogin().isBlank()
                    || observation.choice() == null || observation.evidence() == null)
                return invalid(subject, suppliedRunContext, "malformed participating vote");
            var party = config.partyForHandle(observation.authorLogin());
            if (party.isEmpty() || !seen.add(DelegatedIdentityConfig.handleKey(observation.authorLogin())))
                return invalid(subject, suppliedRunContext, "unmapped or duplicate participating handle");
            if (!subject.sha().equals(observation.evidence().sha()))
                return invalid(subject, suppliedRunContext, "subject SHA mismatch");
            ballots.add(new Ballot(subject, observation.authorLogin(), party.orElseThrow(), observation.choice(), observation.evidence()));
            absent.removeIf(handle -> DelegatedIdentityConfig.handleKey(handle).equals(DelegatedIdentityConfig.handleKey(observation.authorLogin())));
        }
        ballots.sort(Comparator.comparing(ballot -> DelegatedIdentityConfig.handleKey(ballot.handle())));
        return new Result(subject, suppliedRunContext, Routing.PRESENT, ballots, absent, "");
    }
    private static Result invalid(Subject subject, String context, String reason) {
        return new Result(subject, context, Routing.INVALID, List.of(), Set.of(), reason);
    }
}
