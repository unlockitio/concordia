package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.IntakeBatchOutcome.*;

class IntakeBatchOutcomeTest {
    private static IntakeBatchPartition partition(int size) {
        List<Long> numbers = LongStream.rangeClosed(1, size).boxed().toList();
        var times = new HashMap<Long, Instant>();
        numbers.forEach(number -> times.put(number, Instant.EPOCH.plusSeconds(number)));
        return new IntakeBatchPartition("proposal", numbers, times, Math.max(1, size));
    }

    private static SourceOutcome source(IntakeBatchOutcome outcome) {
        return outcome == SKIPPED ? SourceOutcome.skipped(SkipReason.NO_COMPLETE_READY_PIN) : SourceOutcome.of(outcome);
    }

    @Test void generatedMixesAccountForEverySourceExactlyOnce() {
        var random = new Random(7281);
        for (int size = 1; size <= 100; size++) {
            var summary = new Summary(partition(size), 1);
            for (long number = 1; number <= size; number++) {
                assertFalse(summary.complete());
                summary.record(number, source(values()[random.nextInt(values().length)]));
                long sum = 0;
                for (var outcome : values()) sum += summary.count(outcome);
                assertEquals(number, sum);
            }
            assertTrue(summary.complete());
            assertEquals(size, summary.size());
        }
    }

    @Test void rejectsDuplicatesOutsideSourcesAndInvalidReasons() {
        var summary = new Summary(partition(2), 1);
        assertThrows(IllegalArgumentException.class, () -> summary.record(3, source(OPENED)));
        summary.record(1, source(OPENED));
        assertThrows(IllegalArgumentException.class, () -> summary.record(1, source(BLOCKED)));
        assertEquals(1, summary.count(OPENED));
        assertEquals(0, summary.count(BLOCKED));
        assertThrows(IllegalArgumentException.class, () -> SourceOutcome.of(SKIPPED));
        assertThrows(IllegalArgumentException.class, () -> new SourceOutcome(OPENED, SkipReason.INVALID_PIN_SCHEMA));
        assertThrows(NullPointerException.class, () -> SourceOutcome.skipped(null));
    }

    @Test void identityExitPrecedence() {
        for (var other : List.of(BLOCKED, SUBMISSION_UNCERTAIN)) {
            var summary = new Summary(partition(2), 1);
            summary.record(1, source(IDENTITY_MISMATCH));
            summary.record(2, source(other));
            assertEquals(5, summary.exitCode());
        }
        var incomplete = new Summary(partition(2), 1);
        incomplete.record(1, source(IDENTITY_MISMATCH));
        assertEquals(4, incomplete.exitCode());
    }

    @Test void incompleteSummaryIsRejectedAndExitCodeIsDistinct() {
        var summary = new Summary(partition(2), 1);
        assertEquals(4, summary.exitCode());
        assertEquals("incomplete=2", assertThrows(IllegalStateException.class, summary::summaryLine).getMessage());
        summary.record(1, source(OPENED));
        assertEquals("incomplete=1", assertThrows(IllegalStateException.class, summary::summaryLine).getMessage());
    }

    @Test void classificationAndExitTableCoverEveryConstant() {
        var retryable = EnumSet.of(SUBMISSION_UNCERTAIN, NOT_SENT, BLOCKED, PARENT_PENDING, PARENT_ABSENT, SKIPPED);
        var failed = EnumSet.of(BLOCKED, IDENTITY_MISMATCH);
        assertEquals(13, values().length);
        for (var outcome : values()) {
            assertEquals(retryable.contains(outcome), outcome.retryable(), outcome.name());
            assertEquals(!retryable.contains(outcome), outcome.terminal(), outcome.name());
            assertEquals(failed.contains(outcome), outcome.failed(), outcome.name());
            var summary = new Summary(partition(1), 1);
            summary.record(1, source(outcome));
            assertEquals(outcome == IDENTITY_MISMATCH ? 5 : failed.contains(outcome) ? 3 : outcome == SUBMISSION_UNCERTAIN || outcome == NOT_SENT ? 2 : 0,
                summary.exitCode(), outcome.name());
        }
        var both = new Summary(partition(2), 1);
        both.record(1, source(SUBMISSION_UNCERTAIN));
        both.record(2, source(BLOCKED));
        assertEquals(3, both.exitCode());
    }

    @Test void stableSummaryHasLiteralOrderAndZeroCounts() {
        var partition = new IntakeBatchPartition("proposal", List.of(3L, 1L, 2L),
            java.util.Map.of(1L, Instant.EPOCH, 2L, Instant.EPOCH.plusSeconds(1), 3L, Instant.EPOCH.plusSeconds(2)), 2);
        var summary = new Summary(partition, 1);
        summary.record(2, SourceOutcome.skipped(SkipReason.INVALID_PIN_SCHEMA));
        summary.record(1, source(OPENED));
        summary.addVotes(5, 2, 1);
        summary.addVoteSkips(VoteSkipReason.UNMAPPED, 2);
        String expected = "[Intake] batch kind=proposal index=1/2 size=2 digest=45d6ba6d5c500c2c13672bbea765b5b0e15bcc3d86d77fb8f3107a4de4d70003"
            + " opened=1 closed_without_vote=0 already_open=0 opened_elsewhere=0 opened_elsewhere_diverged=0 identity_mismatch=0 submission_uncertain=0 not_sent=0 blocked=0"
            + " parent_pending=0 parent_rejected=0 parent_absent=0 skipped=1"
            + " skipped_no_complete_ready_pin=0 skipped_not_a_proposal_change=0 skipped_closed_without_vote=0 skipped_lifecycle_pending=0 skipped_invalid_pin_schema=1 skipped_unsafe_pin_path=0 skipped_pin_too_large=0"
            + " skipped_no_recognized_milestone_vote_comment=0 skipped_round_evidence_conflict=0"
            + " skipped_amendment_outside_chunk=0 skipped_amendment_side_not_ready=0"
            + " skipped_historical_evidence_changed=0"
            + " skipped_outside_curated_demo_scope=0 skipped_unreadable_pin=0"
            + " skipped_incremental_admit_disabled=0"
            + " skipped_no_champion=0"
            + " skipped_parent_pending=0 skipped_parent_absent=0 skipped_parent_rejected=0"
            + " skipped_evidence_fetch_failed=0 skipped_gitvote_waiting=0"
            + " votes_found_on_github=5 votes_registered_now=2 votes_already_recorded=1"
            + " votes_skipped_unmapped=2 votes_skipped_no_evidence=0 votes_skipped_already_voted=0 votes_skipped_blocked=0 votes_skipped_uncertain=0";
        assertEquals(expected, summary.summaryLine());
        assertEquals(expected, summary.summaryLine());
        assertFalse(summary.summaryLine().contains("\n"));
        assertFalse(summary.summaryLine().contains("\r"));
    }

    @Test void everySkipReasonMatchesAnActualSchedulerEmitter() throws Exception {
        String scheduler = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/org/concordia/babycdf/SourceOpenerScheduler.java"));
        String collector = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/org/concordia/babycdf/SourceEvidenceCollector.java"));
        for (var reason : SkipReason.values()) {
            String key = reason.key();
            if (reason == SkipReason.CLOSED_WITHOUT_VOTE || reason == SkipReason.LIFECYCLE_PENDING) {
                assertTrue(scheduler.contains("recordReason(perSource,number,catalogueReason)"));
                continue;
            }
            assertTrue(scheduler.contains("\"" + key + "\"") || collector.contains("\"" + key + "\""), key);
        }
        assertTrue(scheduler.contains("reason=round_evidence_conflict "));
        assertTrue(scheduler.contains("skipped(proposalSkips,\"round_evidence_conflict\")"));
    }

    @Test void voteTalliesAccumulateAndOverflowAtomically() {
        var summary = new Summary(partition(1), 1);
        summary.record(1, source(OPENED));
        summary.addVotes(1, 2, 3);
        summary.addVotes(4, 5, 6);
        assertTrue(summary.summaryLine().contains(" votes_found_on_github=5 votes_registered_now=7 votes_already_recorded=9"));
        summary.addVotes(0, Long.MAX_VALUE - 7, 0);
        String before = summary.summaryLine();
        assertThrows(ArithmeticException.class, () -> summary.addVotes(1, 1, 1));
        assertEquals(before, summary.summaryLine());
        summary.addVoteSkips(VoteSkipReason.UNMAPPED, 2);
        summary.addVoteSkips(VoteSkipReason.UNMAPPED, 3);
        assertTrue(summary.summaryLine().contains(" votes_skipped_unmapped=5"));
        summary.addVoteSkips(VoteSkipReason.UNMAPPED, Long.MAX_VALUE - 5);
        before = summary.summaryLine();
        assertThrows(ArithmeticException.class, () -> summary.addVoteSkips(VoteSkipReason.UNMAPPED, 1));
        assertEquals(before, summary.summaryLine());
    }

    @Test void skippedReasonsAndVoteVocabularyAreBoundedAndCounted() {
        var summary = new Summary(partition(SkipReason.values().length), 1);
        long number = 1;
        for (var reason : SkipReason.values()) summary.record(number++, SourceOutcome.skipped(reason));
        for (var reason : VoteSkipReason.values()) summary.addVoteSkips(reason, 1);
        for (var reason : SkipReason.values()) assertTrue(summary.summaryLine().contains(" skipped_" + reason.key() + "=1"));
        for (var reason : VoteSkipReason.values()) assertTrue(summary.summaryLine().contains(" votes_skipped_" + reason.key() + "=1"));
        assertEquals(0, summary.exitCode());
        assertThrows(IllegalArgumentException.class, () -> summary.addVotes(-1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> summary.addVoteSkips(VoteSkipReason.BLOCKED, -1));
    }

    @Test void lineContainsOnlyMetadataAndBoundedCountersNotRawBodiesOrSecrets() {
        String rawBody = "private body token=secret\n";
        var numbers = List.of(1L);
        var times = java.util.Map.of(1L, Instant.EPOCH);
        var summary = new Summary(new IntakeBatchPartition("proposal", numbers, times, 1), 1);
        summary.record(1, source(BLOCKED));
        String line = summary.summaryLine();
        assertFalse(line.contains(rawBody));
        assertFalse(line.contains("secret"));
        assertFalse(line.contains("token="));
        assertFalse(line.contains("body"));
        var escaped = new Summary(new IntakeBatchPartition("proposal\n injected=value", numbers, times, 1), 1);
        escaped.record(1, source(OPENED));
        assertTrue(escaped.summaryLine().startsWith("[Intake] batch kind=proposal%0a%20injected%3dvalue index="));
        assertEquals(1, escaped.summaryLine().lines().count());
    }
}
