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
    /**
     * Attribution outcome. {@code unmappedHandles} are GitHub logins that actually voted on the
     * captured table but are outside the configured seven-identity mapping: they are reported and
     * never attributed, while the mapped subset is registered normally. The per-ballot evidence
     * still references the whole captured closure comment, so the recorded evidence stays bound to
     * the real full GitHub table.
     */
    public record Result(Subject subject, String suppliedRunContext, Routing routing, List<Ballot> ballots,
                         Set<String> absentHandles, Set<String> unmappedHandles, String reason) {
        public Result {
            ballots = List.copyOf(ballots);
            absentHandles = Set.copyOf(absentHandles);
            unmappedHandles = Set.copyOf(unmappedHandles);
        }
        public Result(Subject subject, String suppliedRunContext, Routing routing, List<Ballot> ballots,
                      Set<String> absentHandles, String reason) {
            this(subject, suppliedRunContext, routing, ballots, absentHandles, Set.of(), reason);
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
        // Pass 1: observation-wide integrity. Every observation is checked, mapped or not, BEFORE
        // any unmapped voter is excluded. A defect anywhere in the captured table invalidates the
        // whole round; exclusion is only ever applied to a well-formed, verified observation.
        for (var observation : observations) {
            if (observation == null || observation.authorLogin() == null || observation.authorLogin().isBlank()
                    || observation.choice() == null || observation.evidence() == null)
                return invalid(subject, suppliedRunContext, "malformed participating vote");
            if (!validLogin(observation.authorLogin()))
                return invalid(subject, suppliedRunContext, "malformed participating handle");
            if (!subject.sha().equals(observation.evidence().sha()))
                return invalid(subject, suppliedRunContext, "subject SHA mismatch");
        }
        // Pass 2: attribution. Only now is an outside login excluded and counted; it is not a
        // defect of the round. A duplicate by a MAPPED login still fails the whole round closed.
        var ballots = new ArrayList<Ballot>();
        var seen = new HashSet<String>();
        var unmapped = new TreeSet<String>();
        for (var observation : observations) {
            var party = config.partyForHandle(observation.authorLogin());
            if (party.isEmpty()) { unmapped.add(observation.authorLogin()); continue; }
            if (!seen.add(DelegatedIdentityConfig.handleKey(observation.authorLogin())))
                return invalid(subject, suppliedRunContext, "duplicate participating handle");
            ballots.add(new Ballot(subject, observation.authorLogin(), party.orElseThrow(), observation.choice(), observation.evidence()));
            absent.removeIf(handle -> DelegatedIdentityConfig.handleKey(handle).equals(DelegatedIdentityConfig.handleKey(observation.authorLogin())));
        }
        ballots.sort(Comparator.comparing(ballot -> DelegatedIdentityConfig.handleKey(ballot.handle())));
        // Only unmapped voters participated: nothing is attributable, and absence is never a vote.
        if (ballots.isEmpty())
            return new Result(subject, suppliedRunContext, Routing.NONE, List.of(), absent, unmapped, "unmapped");
        return new Result(subject, suppliedRunContext, Routing.PRESENT, ballots, absent, unmapped, "");
    }
    private static Result invalid(Subject subject, String context, String reason) {
        return new Result(subject, context, Routing.INVALID, List.of(), Set.of(), reason);
    }
    /**
     * GitHub login syntax: 1-39 characters, alphanumeric or hyphen, no leading hyphen and no
     * consecutive hyphens. An unmatched string that merely looks non-blank, such as "@h1" with a
     * stray marker or "h1 extra", is a malformed capture, not an outside voter, so it must never
     * be silently reclassified as unmapped.
     */
    static boolean validLogin(String login) {
        return login != null && login.length() <= 39 && login.matches("[A-Za-z0-9](?:-?[A-Za-z0-9])*");
    }
}
