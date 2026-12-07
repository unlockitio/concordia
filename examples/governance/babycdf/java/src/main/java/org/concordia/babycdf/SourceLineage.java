// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.*;

/**
 * Informational proposal lineage: which OTHER proposal rounds also pinned a file path that this
 * proposal pins.
 *
 * <p>This is NOT the formal amendment mechanism. It never binds, never consults a manifest, never
 * produces a {@link VerifiedAmendment}, and never touches {@code amendmentOriginal}, round IDs,
 * votes or watermarks. A related proposal still opens as an ordinary proposal and is voted on as
 * one. The only product of this class is a sentence for the operator log and the demo narration, so
 * that voters are told the round touches ground another round also covers.
 *
 * <p><strong>Pure.</strong> No ledger, no GitHub, no filesystem, no clock. Callers supply the
 * proposal's pinned paths and the receipts they have already read, which is what lets Intake and
 * the Reviewer share one implementation and apply THE SAME RULE on both sides. It does not make
 * their answers identical: the two read different ledger contracts, so the Reviewer's set can be a
 * SUBSET of Intake's. Intake reads active {@code AgendaRoundReceipt} contracts, which outlive the
 * proposals they record; the Reviewer reads active {@code AgendaProposal} contracts, so a round
 * whose proposal has been archived is visible to Intake and not to the Reviewer. Same rule, same
 * verdict for any receipt BOTH can see, never a different rule.
 *
 * <h2>Why paths alone, with no file status</h2>
 *
 * The rule deliberately ignores per-file change status, for two reasons, one of principle and one
 * of fact.
 *
 * <p>The principle: both statuses are worth telling the voters, so discriminating on status would
 * only lose information. If Y's file is already in the tree, X touching that path is a
 * modification of Y's work. If Y has not been merged, X ADDING the same path is a competing
 * proposal for the same file. A voter deciding X benefits from knowing about Y in both cases.
 *
 * <p>The fact: the ledger does not carry status at all. The authoritative Daml declares
 * {@code data FilePin = FilePin with path : Text; blob : Text}
 * (impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml:12), and {@code SourceOpenerLedger.pin} drops
 * the status element of the queue's 4-field pin when it writes {@code ProposalPin}
 * (SourceOpenerLedger.java:51-53). The Reviewer decodes what is on the ledger, so it could never
 * see a status. A status-dependent rule would therefore be computable in Intake and not in the
 * Reviewer, and the two sides would disagree. Paths are the largest thing both sides genuinely
 * hold.
 *
 * <h2>Renames</h2>
 *
 * Intake's ready pin carries a {@code previousPath} for a renamed file; the ledger receipt does
 * not. Including it would make Intake report relations the Reviewer cannot reproduce. It is
 * therefore DROPPED: {@link #paths} takes only {@link SourceEvidence.FilePin#path()}. A rename is
 * consequently invisible to lineage on BOTH sides, which is a deliberate, symmetric blind spot
 * rather than an accident. One shared helper, one answer, everywhere.
 */
public final class SourceLineage {
    private SourceLineage() { }

    /**
     * At most this many related proposals are named, so one log line and one spoken sentence stay
     * bounded no matter how many other rounds touched a popular path.
     *
     * <p>Ten is chosen to be larger than any plausible genuine lineage chain while still fitting a
     * readable line. Relations beyond it are COUNTED, never silently dropped: see
     * {@link Report#more()}.
     */
    public static final int MAX_RELATIONS = 10;

    /**
     * One OTHER proposal round that shares at least one pinned path with the subject.
     *
     * <p>Deliberately not called "earlier": nothing available here establishes opening order.
     *
     * @param number   the other proposal's source number
     * @param roundId  the other proposal's round identifier
     * @param shared   how many paths it shares with the subject, always at least one
     */
    public record Relation(long number, String roundId, int shared) {
        public Relation {
            if (roundId == null || roundId.isBlank()) throw new IllegalArgumentException("lineage relation requires a round");
            if (number < 1 || shared < 1) throw new IllegalArgumentException("lineage relation requires a positive subject and overlap");
        }
    }

    /**
     * An active proposal round receipt, reduced to the three things lineage needs.
     *
     * <p>{@code proposal} must be false for a milestone. Milestones are excluded from lineage: a
     * milestone pin is a {@code DeliveryPin} or a {@code BlockedPin}, so it has no file paths to
     * share, and a delivery is evidence about work already approved rather than a competing claim
     * on a file.
     */
    public record Receipt(long number, String roundId, boolean proposal, Set<String> paths) {
        public Receipt {
            paths = paths == null ? Set.of() : Set.copyOf(paths);
        }
    }

    /**
     * The ordered relations, plus however many were cut by {@link #MAX_RELATIONS}.
     *
     * @param relations the named relations, already ordered and capped
     * @param more      relations found beyond the cap; zero when nothing was cut
     */
    public record Report(List<Relation> relations, int more) {
        public Report { relations = List.copyOf(relations); }
        public boolean present() { return !relations.isEmpty(); }
        /** Total paths shared across the NAMED relations; the cut ones are not counted here. */
        public int sharedPaths() { return relations.stream().mapToInt(Relation::shared).sum(); }
    }

    private static final Report NONE = new Report(List.of(), 0);

    /** The subject's pinned paths, from a collector-side pin. {@code previousPath} is dropped. */
    public static Set<String> paths(List<SourceEvidence.FilePin> files) {
        if (files == null) return Set.of();
        var paths = new LinkedHashSet<String>();
        // Only path(). See the rename note in the class comment: previousPath() exists here but
        // not on the ledger, so using it would make the two sides disagree.
        for (var file : files) if (file != null && file.path() != null && !file.path().isBlank()) paths.add(file.path());
        return Set.copyOf(paths);
    }

    /**
     * Which OTHER proposal rounds share a pinned path with proposal {@code number}.
     *
     * <p>Ordering is deterministic and documented: ascending proposal number, then roundId. It is
     * an ORDER, not a chronology. Number first because it is the stable identity a human
     * recognises; the roundId breaks the tie when one proposal somehow holds two active receipts,
     * which keeps the output stable rather than dependent on ACS iteration order. Nothing here
     * claims which round opened first: a receipt carries no opening order, and reading one would
     * be another ledger query, so the relation is symmetric and the wording stays neutral.
     *
     * @param number   the subject proposal's number
     * @param paths    the subject's pinned paths, from {@link #paths}
     * @param receipts active receipts; milestones and the subject's own rounds are filtered here
     */
    public static Report relations(long number, Set<String> paths, Collection<Receipt> receipts) {
        if (paths == null || paths.isEmpty() || receipts == null || receipts.isEmpty()) return NONE;
        var found = new ArrayList<Relation>();
        for (var receipt : receipts) {
            if (receipt == null || !receipt.proposal()) continue;
            // The subject's OWN rounds are never lineage. A reopened or diverged round for the same
            // proposal shares every path with itself, which would otherwise make every proposal
            // "related" to itself and say nothing.
            if (receipt.number() == number) continue;
            if (receipt.number() < 1 || receipt.roundId() == null || receipt.roundId().isBlank()) continue;
            int shared = 0;
            for (String path : receipt.paths()) if (paths.contains(path)) shared++;
            if (shared > 0) found.add(new Relation(receipt.number(), receipt.roundId(), shared));
        }
        if (found.isEmpty()) return NONE;
        found.sort(Comparator.comparingLong(Relation::number).thenComparing(Relation::roundId));
        // A chain is not special-cased: if Y pinned Z's path and X pins it too, then X overlaps
        // BOTH receipts and both are listed. Lineage is a direct path-overlap relation against
        // every active receipt, never a transitive walk, so it needs no recursion and cannot loop.
        if (found.size() <= MAX_RELATIONS) return new Report(found, 0);
        return new Report(found.subList(0, MAX_RELATIONS), found.size() - MAX_RELATIONS);
    }

    /**
     * The operator log line, or empty when there is no lineage.
     *
     * <p>Carries numbers, round identifiers and counts only: never a file path, a file body, a
     * title or a digest. Paths are omitted on purpose. They are attacker-influenced source content,
     * the count is what the reader needs, and a line naming them could not be bounded. The caller
     * still passes the result through {@code SourceOpenerQueue.oneLine} before logging.
     */
    public static String line(long number, Report report) {
        if (report == null || !report.present()) return "";
        var names = new ArrayList<String>();
        for (var relation : report.relations()) names.add("#" + relation.number() + " round=" + relation.roundId());
        if (report.more() > 0) names.add("+" + report.more() + " more");
        return "[Intake] LINEAGE proposal=#" + number + " relates_to=[" + String.join(", ", names) + "]"
                + " shared_paths=" + report.sharedPaths();
    }

    /**
     * The narration sentence, or empty when there is no lineage.
     *
     * <p>Says plainly that the round is an ordinary proposal, because the whole risk of showing
     * lineage to a room is that it sounds like an amendment to the other proposal.
     */
    public static String sentence(Report report) {
        if (report == null || !report.present()) return "";
        var names = new ArrayList<String>();
        for (var relation : report.relations()) names.add("#" + relation.number());
        String list = names.size() == 1 ? names.getFirst()
                : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
        // NEUTRAL wording, deliberately. Neither side can prove which round opened first: a
        // receipt carries no opening order, and the Reviewer sees active proposals rather than
        // receipts, so calling the other proposal "earlier" would state something unverified and
        // would be plainly false for two concurrently open rounds, which are each related to the
        // other. "Other" is what the evidence supports.
        return "This proposal touches files that other proposal" + (names.size() == 1 ? " " : "s ") + list
                + (report.more() > 0 ? " (and " + report.more() + " more)" : "")
                + " also pinned; it is still an ordinary proposal and is voted on as one.";
    }
}
