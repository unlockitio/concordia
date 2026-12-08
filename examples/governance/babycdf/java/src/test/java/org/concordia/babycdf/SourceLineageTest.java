// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The shared lineage rule, on the pure helper both Intake and the Reviewer call.
 *
 * <p>Everything here is in-process with plain values: the helper has no ledger, GitHub, filesystem
 * or clock, which is exactly what lets one implementation serve two callers that read different
 * sources. The Intake-side and Reviewer-side wiring are tested where they live.
 */
class SourceLineageTest {

    private static SourceLineage.Receipt proposal(long number, String round, String... paths) {
        return new SourceLineage.Receipt(number, round, true, Set.of(paths));
    }
    private static SourceLineage.Receipt milestone(long number, String round, String... paths) {
        return new SourceLineage.Receipt(number, round, false, Set.of(paths));
    }
    private static SourceLineage.Report relations(long number, Set<String> paths, SourceLineage.Receipt... receipts) {
        return SourceLineage.relations(number, paths, List.of(receipts));
    }

    @Test void oneOtherProposalSharingAPathIsRelated() {
        var report = relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md"));
        assertTrue(report.present());
        assertEquals(1, report.relations().size());
        assertEquals(100, report.relations().getFirst().number());
        assertEquals("round-100", report.relations().getFirst().roundId());
        assertEquals(1, report.relations().getFirst().shared());
        assertEquals(0, report.more());
    }

    @Test void twoOtherProposalsAreBothListed() {
        var report = relations(300, Set.of("proposals/a.md", "proposals/b.md"),
                proposal(100, "round-100", "proposals/a.md"),
                proposal(200, "round-200", "proposals/b.md"));
        assertEquals(List.of(100L, 200L), report.relations().stream().map(SourceLineage.Relation::number).toList());
        assertEquals(2, report.sharedPaths());
    }

    /**
     * A chain: Z pinned the path, Y pinned it too, X pins it as well. Every other round holding the
     * path is listed, in ascending proposal-number order. Lineage is a direct overlap
     * against each active receipt, not a transitive walk, so the chain needs no special handling.
     */
    @Test void aChainListsEveryOtherRoundHoldingThePathInAscendingNumberOrder() {
        var report = relations(400, Set.of("proposals/shared.md"),
                // Deliberately supplied newest-first, to prove the ORDER is computed, not inherited.
                proposal(300, "round-300", "proposals/shared.md"),
                proposal(100, "round-100", "proposals/shared.md"),
                proposal(200, "round-200", "proposals/shared.md"));
        assertEquals(List.of(100L, 200L, 300L),
                report.relations().stream().map(SourceLineage.Relation::number).toList(),
                "ascending proposal number is the documented presentation order");
    }

    /** The tie-break is the roundId, so two active receipts for one proposal stay ordered. */
    @Test void twoRoundsForOneOtherProposalAreOrderedByRoundId() {
        var report = relations(500, Set.of("proposals/a.md"),
                proposal(100, "round-b", "proposals/a.md"),
                proposal(100, "round-a", "proposals/a.md"));
        assertEquals(List.of("round-a", "round-b"),
                report.relations().stream().map(SourceLineage.Relation::roundId).toList());
    }

    @Test void theCapNamesTenAndCountsTheRest() {
        var receipts = new ArrayList<SourceLineage.Receipt>();
        for (long number = 1; number <= 13; number++) receipts.add(proposal(number, "round-" + number, "proposals/a.md"));
        var report = SourceLineage.relations(900, Set.of("proposals/a.md"), receipts);
        assertEquals(SourceLineage.MAX_RELATIONS, report.relations().size());
        assertEquals(10, report.relations().size(), "the documented cap is ten");
        assertEquals(3, report.more(), "relations beyond the cap are counted, never dropped silently");
        // The ten named are the ten LOWEST-NUMBERED, which is what the ascending order means.
        assertEquals(List.of(1L,2L,3L,4L,5L,6L,7L,8L,9L,10L),
                report.relations().stream().map(SourceLineage.Relation::number).toList());
        assertTrue(SourceLineage.line(900, report).contains("+3 more"));
        assertTrue(SourceLineage.sentence(report).contains("and 3 more"));
    }

    /**
     * The subject's own other rounds are excluded. A reopened or diverged round for the same
     * proposal shares every path with itself, so without this every proposal would be "related" to
     * itself and the line would carry no information.
     */
    @Test void theSubjectsOwnRoundsAreExcluded() {
        var report = relations(184, Set.of("proposals/a.md"),
                proposal(184, "round-184-first", "proposals/a.md"),
                proposal(184, "round-184-reopened", "proposals/a.md"));
        assertFalse(report.present());
        assertEquals("", SourceLineage.line(184, report));
        assertEquals("", SourceLineage.sentence(report));
    }

    /** A milestone is never lineage, even if a caller hands one over with overlapping paths. */
    @Test void milestonesAreExcluded() {
        var report = relations(200, Set.of("proposals/a.md"),
                milestone(100, "round-100", "proposals/a.md"));
        assertFalse(report.present());
    }

    /**
     * Another proposal that never opened a round is simply absent from the receipts, so it is
     * not listed. The ledger is the only authority here: lineage reports what was actually opened,
     * never what exists on GitHub, because consulting GitHub would cost requests and the opener's
     * own journal is not visible to the Reviewer.
     */
    @Test void aProposalThatNeverOpenedARoundIsNotListed() {
        // Proposal 100 touched the same path but never opened: no receipt exists for it.
        var report = relations(200, Set.of("proposals/a.md"),
                proposal(150, "round-150", "proposals/unrelated.md"));
        assertFalse(report.present());
    }

    @Test void noOverlapIsNoRelation() {
        var report = relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/b.md", "proposals/c.md"));
        assertFalse(report.present());
        assertEquals("", SourceLineage.line(200, report));
    }

    @Test void overlapCountsDistinctSharedPaths() {
        var report = relations(200, Set.of("proposals/a.md", "proposals/b.md", "proposals/c.md"),
                proposal(100, "round-100", "proposals/a.md", "proposals/b.md", "proposals/z.md"));
        assertEquals(2, report.relations().getFirst().shared());
        assertEquals(2, report.sharedPaths());
    }

    @Test void emptyInputsAreNeverLineage() {
        assertFalse(relations(200, Set.of()).present());
        assertFalse(relations(200, Set.of("proposals/a.md")).present());
        assertFalse(SourceLineage.relations(200, null, List.of()).present());
        assertFalse(SourceLineage.relations(200, Set.of("proposals/a.md"), null).present());
    }

    /**
     * {@code previousPath} is dropped, so a rename is invisible to lineage on BOTH sides.
     *
     * <p>This is the documented asymmetry resolution: Intake's pin carries a previous path and the
     * ledger receipt does not, so including it would make Intake report relations the Reviewer
     * could never reproduce. One shared helper, one answer.
     */
    @Test void renamePreviousPathIsDroppedSoBothSidesAgree() {
        var renamed = List.of(new SourceEvidence.FilePin("proposals/new.md", "renamed", "a".repeat(40), "proposals/old.md"));
        assertEquals(Set.of("proposals/new.md"), SourceLineage.paths(renamed),
                "previousPath must not enter the path set");
        // A round holding only the OLD path is therefore not related, on either side.
        assertFalse(relations(200, SourceLineage.paths(renamed),
                proposal(100, "round-100", "proposals/old.md")).present());
        // And the new path still matches normally.
        assertTrue(relations(200, SourceLineage.paths(renamed),
                proposal(100, "round-100", "proposals/new.md")).present());
    }

    /** Status is never consulted: an added file counts exactly like a modified one. */
    @Test void fileStatusIsIrrelevantToTheRule() {
        for (String status : List.of("added", "modified", "changed", "copied", "renamed")) {
            var files = List.of(new SourceEvidence.FilePin("proposals/a.md", status, "a".repeat(40), ""));
            assertTrue(relations(200, SourceLineage.paths(files),
                            proposal(100, "round-100", "proposals/a.md")).present(),
                    "status " + status + " must not change the verdict");
        }
    }

    @Test void pathsIgnoresBlankAndNullEntries() {
        var files = new ArrayList<SourceEvidence.FilePin>();
        files.add(new SourceEvidence.FilePin("proposals/a.md", "modified", "a".repeat(40), ""));
        files.add(new SourceEvidence.FilePin("   ", "modified", "b".repeat(40), ""));
        files.add(null);
        assertEquals(Set.of("proposals/a.md"), SourceLineage.paths(files));
        assertEquals(Set.of(), SourceLineage.paths(null));
    }

    /** The log line carries identities and counts only: never a path, body, title or digest. */
    @Test void theLineCarriesNoFileContentOrPaths() {
        var report = relations(200, Set.of("proposals/secret-name.md"),
                proposal(100, "round-100", "proposals/secret-name.md"));
        String line = SourceLineage.line(200, report);
        assertEquals("[Intake] LINEAGE proposal=#200 relates_to=[#100 round=round-100] shared_paths=1", line);
        assertFalse(line.contains("secret-name"), "no file path may appear in the line");
        // And it survives the existing one-line escaper unchanged, because it is already one line.
        assertEquals(line, SourceOpenerQueue.oneLine(line));
    }

    /** A hostile round identifier cannot inject a second log record, because oneLine escapes it. */
    @Test void aHostileRoundIdentifierCannotBreakTheLogRecord() {
        var report = relations(200, Set.of("proposals/a.md"),
                proposal(100, "round\n[Intake] FORGED", "proposals/a.md"));
        String escaped = SourceOpenerQueue.oneLine(SourceLineage.line(200, report));
        assertFalse(escaped.contains("\n"));
        assertTrue(escaped.contains("\\n"));
    }

    @Test void theSentenceNamesOneTwoAndManyProposalsReadably() {
        assertEquals("This proposal touches files that other proposal #100 also pinned;"
                        + " it is still an ordinary proposal and is voted on as one.",
                SourceLineage.sentence(relations(200, Set.of("proposals/a.md"),
                        proposal(100, "round-100", "proposals/a.md"))));
        assertTrue(SourceLineage.sentence(relations(300, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md"),
                proposal(200, "round-200", "proposals/a.md")))
                .contains("other proposals #100 and #200"));
        assertTrue(SourceLineage.sentence(relations(400, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md"),
                proposal(200, "round-200", "proposals/a.md"),
                proposal(300, "round-300", "proposals/a.md")))
                .contains("#100, #200 and #300"));
        // Every sentence states that voting is unaffected.
        assertTrue(SourceLineage.sentence(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md"))).contains("voted on as one"));
    }

    @Test void malformedRelationsAreRefusedRatherThanReported() {
        assertThrows(IllegalArgumentException.class, () -> new SourceLineage.Relation(0, "round", 1));
        assertThrows(IllegalArgumentException.class, () -> new SourceLineage.Relation(1, "", 1));
        assertThrows(IllegalArgumentException.class, () -> new SourceLineage.Relation(1, "round", 0));
        // A receipt with an unusable identity is skipped, not thrown: one bad ACS row must not stop
        // lineage for every other round.
        assertFalse(relations(200, Set.of("proposals/a.md"),
                new SourceLineage.Receipt(0, "round-100", true, Set.of("proposals/a.md"))).present());
        assertFalse(relations(200, Set.of("proposals/a.md"),
                new SourceLineage.Receipt(100, "", true, Set.of("proposals/a.md"))).present());
    }

    /**
     * THE SYMMETRY CASE. Two rounds that are open at once and share a path are each related to the
     * other, and the wording must survive that: neither may be called "earlier", because nothing
     * available to either side establishes which opened first.
     */
    @Test void twoRoundsSharingAPathAreEachToldAboutTheOtherInNeutralWording() {
        String shared = "proposals/shared.md";
        var roundA = proposal(473, "round-473", shared);
        var roundB = proposal(475, "round-475", shared);
        // #475 is told about #473 ...
        var forB = relations(475, Set.of(shared), roundA, roundB);
        assertEquals(List.of(473L), forB.relations().stream().map(SourceLineage.Relation::number).toList());
        // ... and #473 is told about #475, from the identical rule. The relation is symmetric.
        var forA = relations(473, Set.of(shared), roundA, roundB);
        assertEquals(List.of(475L), forA.relations().stream().map(SourceLineage.Relation::number).toList());
        // Neither sentence claims an order. The lower-numbered round being told about the HIGHER
        // one is exactly the case that made "earlier" false.
        String sentenceForA = SourceLineage.sentence(forA);
        assertEquals("This proposal touches files that other proposal #475 also pinned;"
                + " it is still an ordinary proposal and is voted on as one.", sentenceForA);
        assertFalse(sentenceForA.contains("earlier"), sentenceForA);
        assertFalse(SourceLineage.sentence(forB).contains("earlier"));
        // Nor does the Intake line.
        assertFalse(SourceLineage.line(473, forA).contains("earlier"));
    }

    /**
     * Paths are compared EXACTLY and case-sensitively: equal strings, nothing else.
     *
     * <p>No prefix, no directory-ancestor and no case folding. A prefix rule would relate a
     * proposal to every file beneath a shared directory, and case folding would depend on a
     * filesystem convention Git does not share.
     */
    @Test void pathComparisonIsExactAndCaseSensitive() {
        // A longer path with the subject's path as a prefix is a different file.
        assertFalse(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md.bak")).present());
        // ... and so is the reverse direction.
        assertFalse(relations(200, Set.of("proposals/a.md.bak"),
                proposal(100, "round-100", "proposals/a.md")).present());
        // A different directory depth is a different file, even with the same basename.
        assertFalse(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "a.md")).present());
        assertFalse(relations(200, Set.of("a.md"),
                proposal(100, "round-100", "proposals/a.md")).present());
        // A sibling directory sharing a prefix is not a match either.
        assertFalse(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals-old/a.md")).present());
        // Case differences are different files.
        assertFalse(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/A.md")).present());
        assertFalse(relations(200, Set.of("proposals/README.md"),
                proposal(100, "round-100", "proposals/readme.md")).present());
        // Only exact equality relates.
        assertTrue(relations(200, Set.of("proposals/a.md"),
                proposal(100, "round-100", "proposals/a.md")).present());
    }

    @Test void reportsAndReceiptsAreImmutable() {
        var paths = new HashSet<String>(Set.of("proposals/a.md"));
        var receipt = new SourceLineage.Receipt(100, "round-100", true, paths);
        paths.add("proposals/injected.md");
        assertEquals(Set.of("proposals/a.md"), receipt.paths(), "the receipt must copy its paths");
        var report = relations(200, Set.of("proposals/a.md"), proposal(100, "round-100", "proposals/a.md"));
        assertThrows(UnsupportedOperationException.class, () -> report.relations().clear());
    }
}
