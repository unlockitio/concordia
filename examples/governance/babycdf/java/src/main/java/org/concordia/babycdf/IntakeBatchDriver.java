// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * BATCH lifecycle: one self-contained pass over a single 1-based chunk of the catalogue.
 *
 * <p>A batch is self-contained. It partitions the catalogue from LEDGER data only, collects
 * evidence for the chunk's numbers alone, drains the openings it created, and then registers the
 * delegated votes that already exist on GitHub for the chunk's rounds. It never synthesizes a vote.
 *
 * <p>A batch run writes NO FULL checkpoint. Its journal is its own, and completing a batch does not
 * satisfy INCREMENTAL's {@code requireCompleted()} precondition: only FULL does that.
 *
 * <p>The partition is built from {@code inventory()} plus {@code sourceUpdates()}, which are ledger
 * reads, so selecting a chunk costs ZERO GitHub requests. For milestones the inventory is further
 * restricted to those whose parent proposal is already APPROVED, so a milestone batch actually
 * opens rounds instead of filling up with gated skips. The S4 parent gate still runs inside the
 * collection path as defence in depth.
 */
public final class IntakeBatchDriver {
    /** Ledger-only catalogue reads used to build the partition; no GitHub request is permitted. */
    public interface Catalogue {
        /** Catalogued source numbers of one kind ("proposal" or "milestone"). */
        List<Long> inventory(String kind) throws IOException;
        /** Catalogue {@code updated_at} per source number, for the oldest-first ordering. */
        Map<Long, Instant> sourceUpdates() throws IOException;
        /** Catalogued milestone number to its recorded parent proposal number. */
        Map<Long, Long> milestoneParents() throws IOException;
        /** Parent approval state per parent proposal number. */
        Map<Long, SourceOpenerLedger.ParentState> parentStates(Set<Long> parents) throws IOException;
    }

    /**
     * Chunk-scoped evidence collection and opening. The implementation collects ONLY the supplied
     * numbers; anything outside the chunk must not be requested or collected.
     */
    public interface ChunkCycle {
        /**
         * Collects evidence for exactly {@code chunk} and enqueues what became openable, returning
         * the per-source skip reasons the collector produced.
         */
        Map<Long, IntakeBatchOutcome.SkipReason> collect(List<Long> chunk) throws IOException;
    }

    /** Narrow view of the opener queue: the row snapshot and one proof-backed transition. */
    public interface Queue {
        List<SourceOpenerQueue.Row> snapshot();
        /**
         * One bounded transition restricted to {@code roundScope}. May throw after a durable
         * success, or return "blocked". Rows outside the scope must be left untouched: a batch owns
         * only its chunk, and a stale out-of-chunk row must not be submitted or raise.
         */
        String tick(Set<String> roundScope) throws IOException;
        /**
         * Rows whose receipt collided with this round's immutable identity, taken from the queue's
         * own persisted state rather than parsed out of diagnostic log lines.
         */
        default List<SourceOpenerQueue.Row> identityMismatches() { return List.of(); }
    }

    /** Delegated vote registration restricted to the chunk's rounds. */
    @FunctionalInterface public interface Votes {
        DelegatedVoteScanner.Result cycle(Set<Long> chunk) throws IOException;
    }

    /**
     * Extra ticks allowed beyond one per chunk entry. A chunk of N queued rows needs at most N
     * successful transitions; the constant absorbs the terminal "idle"/"blocked" observation and a
     * bounded number of per-source exceptions that re-read the snapshot without progressing.
     */
    static final int TICK_SLACK = 8;

    private final IntakeBatchConfig config;
    private final Catalogue catalogue;
    private final ChunkCycle chunkCycle;
    private final Queue queue;
    private final Votes votes;
    private final Consumer<String> log;

    public IntakeBatchDriver(IntakeBatchConfig config, Catalogue catalogue, ChunkCycle chunkCycle,
                             Queue queue, Votes votes, Consumer<String> log) {
        this.config = Objects.requireNonNull(config, "batch config");
        this.catalogue = Objects.requireNonNull(catalogue, "catalogue");
        this.chunkCycle = Objects.requireNonNull(chunkCycle, "chunk cycle");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.votes = Objects.requireNonNull(votes, "votes");
        this.log = Objects.requireNonNull(log, "log");
    }

    /**
     * Builds the partition from ledger data alone.
     *
     * <p>Milestones are restricted to approved parents BEFORE partitioning, so the chunk indexes
     * refer to openable milestones only. That is a deliberate choice: partitioning the full
     * milestone inventory would make most chunks entirely gated and a milestone batch would open
     * nothing.
     */
    public IntakeBatchPartition partition() throws IOException {
        var updates = catalogue.sourceUpdates();
        var numbers = new ArrayList<Long>();
        for (long number : catalogue.inventory(config.inventoryKind()))
            if (updates.containsKey(number)) numbers.add(number);
        if (config.milestones()) {
            var parents = catalogue.milestoneParents();
            var states = catalogue.parentStates(numbers.stream().map(parents::get)
                    .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
            numbers.removeIf(number -> {
                Long parent = parents.get(number);
                return parent == null || states.get(parent) != SourceOpenerLedger.ParentState.APPROVED;
            });
        }
        return new IntakeBatchPartition(config.inventoryKind(), numbers, updates, config.size());
    }

    /** Runs the batch and returns its completed accounting. The caller owns the exit code. */
    public IntakeBatchOutcome.Summary run() throws IOException {
        var partition = partition();
        int count = partition.batchCount();
        if (count == 0)
            throw new IllegalArgumentException(IntakeBatchConfig.INDEX + " " + config.index()
                    + ": no valid batch indexes (0 batches) for kind=" + config.kind()
                    + "; the catalogue holds no eligible source of that kind");
        if (config.index() > count)
            throw new IllegalArgumentException(IntakeBatchConfig.INDEX + " " + config.index()
                    + ": valid range 1.." + count + " (batchCount=" + count + ", size=" + config.size()
                    + ", kind=" + config.kind() + ")");
        var chunk = partition.batch(config.index());
        var summary = new IntakeBatchOutcome.Summary(partition, config.index());
        log.accept("[Intake] batch kind=" + config.kind() + " index=" + config.index() + "/" + count
                + " size=" + chunk.size() + " digest=" + partition.snapshotDigest()
                + " sources=[" + join(chunk) + "]");

        // Rows already terminal before this run: recorded as-is and never resubmitted.
        var before = statesByNumber();
        // A collection-phase failure must still produce a summary and a non-zero exit. The chunk
        // sources that never reached a row are then reported from the failure, not silently lost.
        Map<Long, IntakeBatchOutcome.SkipReason> skips = Map.of();
        String collectionFailure = null;
        try { skips = chunkCycle.collect(chunk); }
        catch (IOException | RuntimeException failure) {
            collectionFailure = oneLine(String.valueOf(failure.getMessage()));
            // The message alone cannot tell DNS from connect, TLS, timeout or an HTTP status: every
            // one of them arrived here as the single fixed string "evidence transport failed". The
            // cause TYPE chain and the sanitized GitHub status are added for exactly that, and no
            // cause MESSAGE is logged: a transport exception quotes request headers, which carry
            // the authorization credential.
            log.accept("[Intake] batch collection failed: " + collectionFailure
                    + " " + diagnostic(failure)
                    + "; reporting persisted state for the chunk");
        }
        drain(chunk.size(), roundScope(chunk));
        var after = statesByNumber();
        var mismatched = new java.util.HashSet<String>();
        for (var row : queue.identityMismatches()) mismatched.add(row.binding().roundId());

        // A failed collection casts no votes: the chunk's state is unknown, so nothing is registered.
        var voteResult = collectionFailure == null ? registerVotes(chunk)
                : new DelegatedVoteScanner.Result(List.of());
        for (long number : chunk)
            summary.record(number, outcomeOf(number, before, after, skips, mismatched, collectionFailure));
        tallyVotes(summary, voteResult);
        return summary;
    }

    /** The chunk's round identifiers, taken from the queue's own bindings. */
    private Set<String> roundScope(List<Long> chunk) {
        var members = Set.copyOf(chunk);
        var rounds = new java.util.HashSet<String>();
        for (var row : queue.snapshot())
            if (members.contains(row.binding().number())) rounds.add(row.binding().roundId());
        return rounds;
    }

    /**
     * Drains the chunk's openings, tolerating a {@code tick()} that throws AFTER it durably
     * persisted success (a lost acknowledgement, or classification after a failed {@code openAt}).
     *
     * <p>Such an exception is per-source and not a reason to stop: the row may already be terminal
     * on the ledger. The loop therefore logs it, re-reads the snapshot and keeps going while any row
     * is still {@code queued}. It never resubmits a terminal row, because progress is decided by the
     * persisted row state rather than by the return value of the call that failed.
     *
     * <p>The loop is bounded at one tick per chunk entry plus {@link #TICK_SLACK}. On exhaustion it
     * stops and leaves the remaining rows to be reported from their actual persisted state, which
     * yields SUBMISSION_UNCERTAIN or BLOCKED rather than a retry.
     */
    private void drain(int chunkSize, Set<String> roundScope) {
        int budget = chunkSize + TICK_SLACK;
        for (int attempt = 0; attempt < budget; attempt++) {
            if (queue.snapshot().stream().noneMatch(row -> row.state() == SourceOpenerQueue.State.queued
                    && roundScope.contains(row.binding().roundId()))) return;
            try {
                String result = queue.tick(roundScope);
                // "blocked" is an early return, not an exception: the row carries its own reason and
                // another tick may still move a different queued row.
                if (result.equals("idle")) return;
            } catch (IOException | RuntimeException failure) {
                // Durable success may already have happened; re-read rather than resubmit.
                log.accept("[Intake] batch tick failure; re-reading snapshot reason="
                        + oneLine(String.valueOf(failure.getMessage())));
            }
        }
        long remaining = queue.snapshot().stream()
                .filter(row -> row.state() == SourceOpenerQueue.State.queued)
                .filter(row -> roundScope.contains(row.binding().roundId())).count();
        if (remaining > 0)
            log.accept("[Intake] batch tick budget exhausted queued_remaining=" + remaining
                    + "; reporting persisted state without resubmission");
    }

    /**
     * Registers delegated votes for the chunk's rounds only.
     *
     * <p>Filtering is by CHUNK MEMBERSHIP, not by "rounds this process opened", so a crash between
     * opening and voting still lets a re-run finish the voting. A vote failure is reported and never
     * fails the batch's opening accounting.
     */
    private DelegatedVoteScanner.Result registerVotes(List<Long> chunk) {
        try { return votes.cycle(Set.copyOf(chunk)); }
        catch (IOException | RuntimeException failure) {
            log.accept("[Intake] batch delegated votes paused: " + oneLine(String.valueOf(failure.getMessage())));
            return new DelegatedVoteScanner.Result(List.of());
        }
    }

    private void tallyVotes(IntakeBatchOutcome.Summary summary, DelegatedVoteScanner.Result result) {
        long found = 0, registered = 0, already = 0;
        var skips = new LinkedHashMap<IntakeBatchOutcome.VoteSkipReason, Long>();
        for (var outcome : result.outcomes()) {
            found += outcome.votesFoundOnGitHub();
            registered += outcome.newlyRegisteredVoters().size();
            already += outcome.previouslyRecordedVoters().size();
            if (!outcome.unmappedHandles().isEmpty())
                skips.merge(IntakeBatchOutcome.VoteSkipReason.UNMAPPED,
                        (long) outcome.unmappedHandles().size(), Long::sum);
            var reason = switch (outcome.status()) {
                case NO_PARTICIPANTS -> IntakeBatchOutcome.VoteSkipReason.NO_EVIDENCE;
                case ALREADY_RECORDED -> IntakeBatchOutcome.VoteSkipReason.ALREADY_VOTED;
                case BLOCKED -> IntakeBatchOutcome.VoteSkipReason.BLOCKED;
                case UNCERTAIN -> IntakeBatchOutcome.VoteSkipReason.UNCERTAIN;
                case RECORDED -> null;
            };
            if (reason != null) skips.merge(reason, 1L, Long::sum);
        }
        summary.addVotes(found, registered, already);
        for (var entry : skips.entrySet()) summary.addVoteSkips(entry.getKey(), entry.getValue());
    }

    /** Persisted queue state per source number, for the rounds this opener knows. */
    private Map<Long, SourceOpenerQueue.Row> statesByNumber() {
        var rows = new LinkedHashMap<Long, SourceOpenerQueue.Row>();
        for (var row : queue.snapshot()) {
            var existing = rows.get(row.binding().number());
            // A later round for the same source supersedes an earlier one for reporting purposes.
            if (existing == null || rank(row.state()) >= rank(existing.state()))
                rows.put(row.binding().number(), row);
        }
        return rows;
    }

    /** Reporting precedence when one source has several rows; terminal success ranks highest. */
    private static int rank(SourceOpenerQueue.State state) {
        return switch (state) {
            case completed, proven_open -> 4;
            case opened_elsewhere, opened_elsewhere_diverged -> 3;
            case blocked -> 2;
            case submission_uncertain -> 1;
            case queued -> 0;
        };
    }

    /**
     * Maps one chunk source to exactly one outcome.
     *
     * <p>A source already proven open BEFORE this run is ALREADY_OPEN, which is what distinguishes
     * an idempotent re-run from a first pass: the second run of the same batch opens nothing and
     * reports the same rounds as already open.
     */
    private IntakeBatchOutcome.SourceOutcome outcomeOf(long number,
            Map<Long, SourceOpenerQueue.Row> before, Map<Long, SourceOpenerQueue.Row> after,
            Map<Long, IntakeBatchOutcome.SkipReason> skips, Set<String> mismatched,
            String collectionFailure) {
        var row = after.get(number);
        if (row == null) {
            var reason = skips.get(number);
            // C5: the parent gate reports through the skip map, so the dedicated PARENT_* outcomes
            // are produced HERE. They were previously unreachable in production.
            if (reason != null) {
                // An evidence fetch failure is NOT a benign skip. SKIPPED is retryable but not
                // failed, so reporting it that way would exit 0 and call a chunk that never read
                // its sources a success. BLOCKED is the existing reason for "a real opening
                // failure, needs remediation, retryable", which is exactly this case, and it keeps
                // the documented exit 3 for a partially failed batch.
                if (reason == IntakeBatchOutcome.SkipReason.CLOSED_WITHOUT_VOTE)
                    return IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.CLOSED_WITHOUT_VOTE);
                if (reason == IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED)
                    return IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.BLOCKED);
                var parent = PARENT_OUTCOMES.get(reason);
                return parent != null ? IntakeBatchOutcome.SourceOutcome.of(parent)
                        : IntakeBatchOutcome.SourceOutcome.skipped(reason);
            }
            // No row and no skip reason: if collection failed, this source is genuinely unknown
            // rather than skipped, so it must not be reported as a benign skip.
            return collectionFailure == null
                    ? IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN)
                    : IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.BLOCKED);
        }
        if (mismatched.contains(row.binding().roundId()))
            return IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.IDENTITY_MISMATCH);
        var priorState = before.containsKey(number) ? before.get(number).state() : null;
        boolean openedBefore = priorState == SourceOpenerQueue.State.proven_open
                || priorState == SourceOpenerQueue.State.completed;
        return switch (row.state()) {
            case proven_open, completed -> IntakeBatchOutcome.SourceOutcome.of(
                    openedBefore || adopted(row.reason()) ? IntakeBatchOutcome.ALREADY_OPEN : IntakeBatchOutcome.OPENED);
            case opened_elsewhere -> IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.OPENED_ELSEWHERE);
            case opened_elsewhere_diverged ->
                    IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.OPENED_ELSEWHERE_DIVERGED);
            case submission_uncertain ->
                    IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.SUBMISSION_UNCERTAIN);
            // A row still queued after the bounded drain never opened and was never proven: it is
            // reported as uncertain rather than silently retried or called a skip.
            case queued -> IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.SUBMISSION_UNCERTAIN);
            // A gated milestone creates no queue row at all, so a blocked row is always a real
            // opening failure. The parent verdicts arrive through the skip map above.
            case blocked -> IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.BLOCKED);
        };
    }

    /** C5: parent gate skip reasons to their dedicated outcomes. */
    private static final Map<IntakeBatchOutcome.SkipReason, IntakeBatchOutcome> PARENT_OUTCOMES = Map.of(
            IntakeBatchOutcome.SkipReason.PARENT_PENDING, IntakeBatchOutcome.PARENT_PENDING,
            IntakeBatchOutcome.SkipReason.PARENT_ABSENT, IntakeBatchOutcome.PARENT_ABSENT,
            IntakeBatchOutcome.SkipReason.PARENT_REJECTED, IntakeBatchOutcome.PARENT_REJECTED);

    /** A proof that adopted an existing receipt is ALREADY_OPEN, not an opening this run performed. */
    private static boolean adopted(String reason) {
        return reason != null && reason.contains("adopted_existing_receipt");
    }

    private static String join(List<Long> numbers) {
        var text = new StringBuilder();
        for (int i = 0; i < numbers.size(); i++) {
            if (i > 0) text.append(',');
            text.append(numbers.get(i).longValue());
        }
        return text.toString();
    }

    private static String oneLine(String value) {
        return value.replace('\n', ' ').replace('\r', ' ');
    }

    /** Hard cap on the added diagnostic, so one failure cannot flood or wrap a log record. */
    static final int DIAGNOSTIC_MAX = 200;

    /**
     * Bounded, single-line cause diagnostic for a collection failure.
     *
     * <p>Exception TYPE simple names only, outermost first, plus the sanitized status summary of a
     * {@link GitHubFetchFailure}. No cause MESSAGE is included: an HTTP client exception message
     * quotes the request headers, and the authorization credential is one of them. The type chain
     * is what actually separates DNS from connect, TLS, timeout and an HTTP status, and a class
     * name is code identity rather than request content.
     */
    static String diagnostic(Throwable failure) {
        var types = new StringBuilder();
        for (Throwable walk = failure; walk != null && types.length() < DIAGNOSTIC_MAX; walk = walk.getCause()) {
            if (!types.isEmpty()) types.append("<-");
            types.append(walk.getClass().getSimpleName());
            if (walk.getCause() == walk) break;
        }
        String status = failure instanceof IOException io
                ? GitHubFetchFailure.safeSummary(io)
                : GitHubFetchFailure.Code.transport.name();
        String line = "cause=" + types + " status=" + status;
        if (line.length() > DIAGNOSTIC_MAX) line = line.substring(0, DIAGNOSTIC_MAX);
        // The strong sanitizer, not this class's newline-only oneLine: a status summary is built
        // from fixed enums and digit-validated headers, but the single-line guarantee is asserted
        // by the payload guard and must hold against every control character.
        return SourceOpenerQueue.oneLine(line);
    }
}
