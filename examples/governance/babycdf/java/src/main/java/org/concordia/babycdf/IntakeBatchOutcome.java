package org.concordia.babycdf;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure accounting for a single source and a single selected batch; no Intake wiring. */
public enum IntakeBatchOutcome {
    /** Opened successfully; terminal. */
    OPENED(false, false),
    /** Administrative catalogue annotation, never a voting outcome. */
    CLOSED_WITHOUT_VOTE(false, false),
    /** Previously opened with matching evidence; terminal. */
    ALREADY_OPEN(false, false),
    /** Another opener opened matching evidence; terminal. */
    OPENED_ELSEWHERE(false, false),
    /** Another opener opened different evidence; terminal, report-only. */
    OPENED_ELSEWHERE_DIVERGED(false, false),
    /** A receipt collided with this round's immutable identity; terminal failure. */
    IDENTITY_MISMATCH(false, true),
    /** Submission result needs reconciliation; retryable, never an instruction to resubmit blindly. */
    SUBMISSION_UNCERTAIN(true, false),
    /**
     * The journal records no outstanding submission of this round. The ledger may still hold a record
     * of it, so a later run sends it only after reconciliation and fresh validation; retryable.
     */
    NOT_SENT(true, false),
    /** Opening blocked and needs remediation; retryable failure. */
    BLOCKED(true, true),
    /** A parent round is open on the ledger with no resolution yet; retryable. */
    PARENT_PENDING(true, false),
    /** A parent round resolved no, lapsed or undecided; terminal, never retried. */
    PARENT_REJECTED(false, false),
    /** No parent round exists on the ledger; retryable once one appears. */
    PARENT_ABSENT(true, false),
    /** Source skipped for a bounded reason; retryable on a later snapshot. */
    SKIPPED(true, false);

    private final boolean retryable;
    private final boolean failed;

    IntakeBatchOutcome(boolean retryable, boolean failed) {
        this.retryable = retryable;
        this.failed = failed;
    }

    public boolean retryable() { return retryable; }
    public boolean terminal() { return !retryable; }
    public boolean failed() { return failed; }

    /** Bounded source-skip vocabulary; reasons never contain raw source content. */
    public enum SkipReason {
        NO_COMPLETE_READY_PIN,
    /** Complete files evidence contains no added or modified non-template proposal Markdown. */
    NOT_A_PROPOSAL_CHANGE,
        CLOSED_WITHOUT_VOTE,
        LIFECYCLE_PENDING,
        INVALID_PIN_SCHEMA,
        UNSAFE_PIN_PATH,
        PIN_TOO_LARGE,
        NO_RECOGNIZED_MILESTONE_VOTE_COMMENT,
        ROUND_EVIDENCE_CONFLICT,
        /**
         * A proposal the amendment manifest names as an AMENDING side, in a batch that does not own
         * every manifest entry. It must not open as a plain proposal: the plain binding carries an
         * empty {@code amendmentOriginal}, so a later FULL that binds the same round with the
         * amendment lineage would collide on {@code RoundEvidenceConflict} and the amendment round
         * would stay blocked permanently. The source is skipped and retried by the batch that owns
         * the whole entry, or by FULL.
         */
        AMENDMENT_OUTSIDE_CHUNK,
        /**
         * An amending side that could not be processed because some side of its manifest entry had
         * no ready pin, in a cycle that has NO CHUNK (FULL or INCREMENTAL). It is the chunkless
         * counterpart of {@link #AMENDMENT_OUTSIDE_CHUNK}: the manifest was dropped before parsing,
         * because {@code VerifiedAmendment.parse} requires a ready pin for both sides and would
         * otherwise abort the cycle. The amending side is skipped rather than opened as a plain
         * proposal, for the same lineage reason, and the cycle log names the unready sides and why.
         *
         * <p>Reporting this as {@code amendment_outside_chunk} would claim a chunk boundary that
         * does not exist in those lifecycles.
         */
        AMENDMENT_SIDE_NOT_READY,
        /**
         * A proposal whose historical selection was withdrawn because the snapshot the round would
         * bind no longer supports the replay: an assignee appeared, a reopen or trusted closure
         * landed, or the bound document is not the classified one.
         *
         * <p>A DELIBERATE, reasoned withhold, not an infrastructure failure. Nothing was
         * unreachable: the evidence was read and found not to support a replay, so the capability
         * was refused. It is therefore a SKIPPED reason and leaves the batch exit code unchanged,
         * exactly like every other reasoned skip here. Reporting it as
         * {@code EVIDENCE_FETCH_FAILED} would turn a correct refusal into a failed batch and claim
         * a transport problem that did not occur.
         */
        HISTORICAL_EVIDENCE_CHANGED,
        OUTSIDE_CURATED_DEMO_SCOPE,
        UNREADABLE_PIN,
        /**
         * An eligible source that INCREMENTAL did not admit for opening, because the configured
         * {@code INTAKE_INCREMENTAL_ADMIT} mode does not own it and it has no journal row yet.
         *
         * <p>Emitted under BOTH narrowing modes, for the same underlying fact with a different
         * width: under {@code none} for any source without a journal row, and under {@code new}
         * for a source that is OLD, meaning its number is at or below the durable admission
         * boundary (or no boundary is established yet). Opening it is a batch's job; the source is
         * neither failed nor lost.
         */
        INCREMENTAL_ADMIT_DISABLED,
        /**
         * A proposal with no champion. The champion is the pull request's GitHub ASSIGNEE, and one
         * or more assignees is a champion; an unassigned proposal has none and opens no vote round.
         *
         * <p>Retryable, and deliberately so: assignment happens on GitHub, and this repository
         * records no evidence that GitHub bumps a pull request's {@code updated_at} when an
         * assignee is added. Advancing the collection watermark for an unassigned proposal could
         * therefore hide it forever, exactly as it would for {@link #PARENT_PENDING}.
         *
         * <p>COST of that retry: the assignees are read from the FIRST {@code /pulls/<n>} response
         * and the collection stops there, so an unchampioned proposal costs exactly ONE GitHub
         * request per cycle under {@code admit=all}, rather than the four a full collection makes.
         * Under {@code admit=none} it costs ZERO, because a source with no journal row is not
         * collected at all. A championed proposal pays nothing extra: the first response is reused.
         *
         * <p>Nothing is retained for an unchampioned proposal, which is what keeps the retry safe:
         * the evidence manifest hashes the collection timestamps, so retaining a batch every cycle
         * would grow the journal without bound until {@code retainEvidence} refused at 1000 files
         * and every cycle failed.
         *
         * <p>The rule gates OPENING only. A round already open is untouched, and losing the
         * champion afterwards is out of scope.
         */
        NO_CHAMPION,
        /** A parent round is open on the demo ledger without a resolution; retried each cycle. */
        PARENT_PENDING,
        /** No parent round exists on the demo ledger; retried each cycle. */
        PARENT_ABSENT,
        /** The parent round resolved against approval; never retried. */
        PARENT_REJECTED,
        /**
         * A GitHub EVIDENCE fetch failed for this source, so the cycle could not decide about it.
         *
         * <p>Recorded per source, which is the point: an escaping {@code IOException} from the
         * collection loops used to abort the whole cycle, so one unreachable source reported an
         * entire chunk blocked. The loop now continues with the next source.
         *
         * <p>Retryable, and it must never advance a collection watermark: the source was not read,
         * so it stays exactly as retryable as an unreached one, like {@link #PARENT_PENDING}.
         *
         * <p>In a BATCH this maps to {@code BLOCKED}, not {@code SKIPPED}: a source whose evidence
         * could not be read is a real failure needing remediation, and {@code SKIPPED} is not a
         * failed outcome, so a chunk that read nothing would otherwise exit zero.
         */
        EVIDENCE_FETCH_FAILED,
        /** The source was read and its GitVote history is coherent, but a vote has not settled yet. */
        GITVOTE_WAITING;

        public String key() { return name().toLowerCase(Locale.ROOT); }
    }

    /** Bounded delegated-vote skip vocabulary. */
    public enum VoteSkipReason {
        UNMAPPED, NO_EVIDENCE, ALREADY_VOTED, BLOCKED, UNCERTAIN;
        public String key() { return name().toLowerCase(Locale.ROOT); }
    }

    /** SKIPPED requires a reason; every other outcome forbids one. */
    public record SourceOutcome(IntakeBatchOutcome outcome, SkipReason reason) {
        public SourceOutcome {
            Objects.requireNonNull(outcome, "outcome");
            if ((outcome == SKIPPED) != (reason != null))
                throw new IllegalArgumentException("only SKIPPED requires a reason");
        }
        public static SourceOutcome of(IntakeBatchOutcome outcome) { return new SourceOutcome(outcome, null); }
        public static SourceOutcome skipped(SkipReason reason) {
            return new SourceOutcome(SKIPPED, Objects.requireNonNull(reason, "reason"));
        }
    }

    /** Mutable in-memory accumulator. Incomplete summaries are rejected. */
    public static final class Summary {
        private final String kind;
        private final int index;
        private final int batchCount;
        private final String digest;
        private final Set<Long> sources;
        private final Map<Long, SourceOutcome> outcomes = new HashMap<>();
        private final EnumMap<VoteSkipReason, Long> voteSkips = new EnumMap<>(VoteSkipReason.class);
        private final Map<String, IntakeBatchOutcome> roundOutcomes = new HashMap<>();
        private int partiallyOpened;
        private long waiting;

        void recordRound(String round, IntakeBatchOutcome outcome) { roundOutcomes.put(round, outcome); }
        public Map<String, IntakeBatchOutcome> roundOutcomes() { return Map.copyOf(roundOutcomes); }
        /** A source whose GitVote has not settled, counted even when another of its rounds is open. */
        void markWaiting() { waiting++; }
        void markPartiallyOpened() { partiallyOpened++; }

        private long votesFound;
        private long votesRegistered;
        private long votesAlreadyRecorded;

        public Summary(IntakeBatchPartition partition, int index) {
            Objects.requireNonNull(partition, "partition");
            this.kind = partition.kind();
            this.index = index;
            this.batchCount = partition.batchCount();
            this.digest = partition.snapshotDigest();
            this.sources = new HashSet<>(partition.batch(index));
        }

        public void record(long source, SourceOutcome outcome) {
            Objects.requireNonNull(outcome, "outcome");
            if (!sources.contains(source)) throw new IllegalArgumentException("source outside batch: " + source);
            if (outcomes.putIfAbsent(source, outcome) != null)
                throw new IllegalArgumentException("source already recorded: " + source);
        }

        public boolean complete() { return outcomes.size() == sources.size(); }
        public int size() { return sources.size(); }
        public long count(IntakeBatchOutcome outcome) {
            Objects.requireNonNull(outcome, "outcome");
            return outcomes.values().stream().filter(value -> value.outcome() == outcome).count();
        }

        public void addVotes(long foundOnGithub, long registeredNow, long alreadyRecorded) {
            if (foundOnGithub < 0 || registeredNow < 0 || alreadyRecorded < 0)
                throw new IllegalArgumentException("vote tallies must be nonnegative");
            long found = Math.addExact(votesFound, foundOnGithub);
            long registered = Math.addExact(votesRegistered, registeredNow);
            long already = Math.addExact(votesAlreadyRecorded, alreadyRecorded);
            votesFound = found;
            votesRegistered = registered;
            votesAlreadyRecorded = already;
        }

        public void addVoteSkips(VoteSkipReason reason, long count) {
            Objects.requireNonNull(reason, "reason");
            if (count < 0) throw new IllegalArgumentException("vote skips must be nonnegative");
            voteSkips.put(reason, Math.addExact(voteSkips.getOrDefault(reason, 0L), count));
        }

        /** 0: complete without uncertainty/failure (including all-skipped); 2: uncertain or not sent;
         * 3: failed (takes precedence over uncertainty); 4: incomplete; 5: receipt identity mismatch,
         * which outranks the other failures because such a collision is never benign divergence.
         * Parent verdicts are not execution failures. */
        public int exitCode() {
            if (!complete()) return 4;
            if (count(IDENTITY_MISMATCH) > 0) return 5;
            if (outcomes.values().stream().anyMatch(value -> value.outcome().failed())) return 3;
            return count(SUBMISSION_UNCERTAIN) + count(NOT_SENT) > 0 ? 2 : 0;
        }

        public String summaryLine() {
            if (!complete()) throw new IllegalStateException("incomplete=" + (sources.size() - outcomes.size()));
            var line = new StringBuilder("[Intake] batch kind=").append(token(kind))
                .append(" index=").append(index).append('/').append(batchCount)
                .append(" size=").append(sources.size()).append(" digest=").append(digest);
            for (var outcome : values())
                line.append(' ').append(outcome.name().toLowerCase(Locale.ROOT)).append('=').append(count(outcome));
            for (var reason : SkipReason.values()) {
                long count = outcomes.values().stream().filter(value -> value.reason() == reason).count();
                line.append(" skipped_").append(reason.key()).append('=').append(count);
            }
            if (waiting > 0) line.append(" gitvote_waiting=").append(waiting);
            if (partiallyOpened > 0) line.append(" partially_opened=").append(partiallyOpened);
            line.append(" votes_found_on_github=").append(votesFound)
                .append(" votes_registered_now=").append(votesRegistered)
                .append(" votes_already_recorded=").append(votesAlreadyRecorded);
            for (var reason : VoteSkipReason.values())
                line.append(" votes_skipped_").append(reason.key()).append('=').append(voteSkips.getOrDefault(reason, 0L));
            return line.toString();
        }

        private static String token(String value) {
            var result = new StringBuilder();
            for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
                int c = b & 255;
                if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-')
                    result.append((char) c);
                else result.append('%').append(Character.forDigit(c >>> 4, 16)).append(Character.forDigit(c & 15, 16));
            }
            return result.toString();
        }
    }
}
