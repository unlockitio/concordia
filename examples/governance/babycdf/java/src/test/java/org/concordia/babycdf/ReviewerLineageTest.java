// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * The Reviewer's informational lineage sentence, driven through the real
 * {@link AgendaFollowingReview} cycle over fake ledger agendas.
 *
 * <p>Read-only throughout. The Reviewer has no publication seam at all, so the no-post guarantee is
 * structural rather than a flag; what these tests add is that lineage introduces no ledger query
 * beyond the agenda events the cycle already reads, and no GitHub request beyond the evidence the
 * review already fetches.
 */
class ReviewerLineageTest {

    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    private static ValueOuterClass.Value party() {
        return ValueOuterClass.Value.newBuilder().setParty("opener").build();
    }
    private static ValueOuterClass.Value some(ValueOuterClass.Value v) {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();
    }
    private static ValueOuterClass.Value none() {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();
    }

    private static final String CONTENT = "hello immutable evidence\n";
    private static String blob() { return EvidenceBundle.blob(CONTENT); }
    private static String head(long number) { return String.format("%040x", 0x7EAD0000L + number); }

    /** An active AgendaProposal for {@code number}, pinning {@code filePath}. */
    private static EventOuterClass.CreatedEvent proposal(long number, String round, String filePath)
            throws Exception {
        var observation = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + ConcordiaDemoScope.REPO + "/pull/" + number, "Concordia",
                SourceObservation.hash("body"), "open", NOW, NOW, null, "", false,
                SourceObservation.hash("body"), false);
        var wire = observation(observation);
        String fingerprint = SourceCatalogueDigest.digest(wire.getRecord());
        var pin = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor("ProposalPin").setValue(record("headCommit", text(head(number)),
                        "files", ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                                .addElements(record("path", text(filePath), "blob", text(blob())))).build()))).build();
        var snapshot = record("sourceCid", ValueOuterClass.Value.newBuilder().setContractId("credential-" + number).build(),
                "opener", party(), "observation", wire, "fingerprint", text(fingerprint),
                "version", integer(1), "previousDigest", none(),
                "evidenceDigest", text(observation.bodySha256()), "pin", pin,
                "roundId", text(round), "originalProposal", integer(number), "previousRound", none());
        return EventOuterClass.CreatedEvent.newBuilder().setContractId("proposal-" + round)
                .addSignatories("opener").addWitnessParties("opener")
                .setCreateArguments(record("opener", party(), "roundId", text(round),
                        "subject", record("url", text(observation.url()), "body", text(fingerprint)),
                        "sourceSnapshot", some(snapshot)).getRecord())
                .build();
    }

    /** Serves the pinned tree and blob for whatever path the round pinned. */
    private static Advisory.Api evidence(List<String> requests, String... paths) {
        return path -> {
            requests.add(path);
            if (path.contains("trees")) {
                var tree = new StringBuilder("{\"truncated\":false,\"tree\":[");
                for (int i = 0; i < paths.length; i++) {
                    if (i > 0) tree.append(',');
                    tree.append("{\"path\":\"").append(paths[i]).append("\",\"type\":\"blob\",\"sha\":\"")
                            .append(blob()).append("\"}");
                }
                return Advisory.JSON.readTree(tree.append("]}").toString());
            }
            return Advisory.JSON.readTree("{\"encoding\":\"base64\",\"content\":\""
                    + Base64.getEncoder().encodeToString(CONTENT.getBytes(StandardCharsets.UTF_8)) + "\"}");
        };
    }

    private static Reviewer.LedgerRuleGateway gateway(List<EventOuterClass.CreatedEvent> events,
            java.util.concurrent.atomic.AtomicInteger reads) {
        return new Reviewer.LedgerRuleGateway() {
            public List<Reviewer.EffectiveRule> activeRules() {
                return List.of(new Reviewer.EffectiveRule("rule-1", "architecture-review", 1,
                        List.of(new Advisory.Clause("criterion", "anchor", "hello immutable evidence",
                                "conflict", "forbidden"))));
            }
            public List<EventOuterClass.CreatedEvent> agendaEvents() {
                if (reads != null) reads.incrementAndGet();
                return events;
            }
            public String roundOutcome(IntegratedAgendaSnapshot agenda) { return "PENDING"; }
        };
    }

    private static JsonNode reviewFor(JsonNode result, long number) {
        for (JsonNode review : result.path("reviews"))
            if (review.path("number").asLong() == number) return review;
        throw new AssertionError("no review for #" + number + " in " + result);
    }

    // ----- the sentence appears, and only when it should -----

    /**
     * Two active proposal rounds pin the SAME path, so each is told about the other: #475 is
     * related to #473 and vice versa. The sentence names the other proposal and states that the
     * round is still ordinary.
     */
    @Test void theSentenceNamesTheOtherProposalSharingAPath() throws Exception {
        String shared = "proposals/concordia-shared.md";
        var events = List.of(proposal(473, "round-473", shared), proposal(475, "round-475", shared));
        var requests = new ArrayList<String>();
        var result = new AgendaFollowingReview(evidence(requests, shared)).cycle(gateway(events, null));
        String sentence = Advisory.value(reviewFor(result, 475), "lineage");
        assertFalse(sentence.isBlank(), result.toString());
        assertTrue(sentence.contains("#473"), sentence);
        assertTrue(sentence.contains("still an ordinary proposal"), sentence);
        assertTrue(sentence.contains("voted on as one"), sentence);
        // And #473 is itself told about #475: the relation is symmetric, by the same rule.
        assertTrue(Advisory.value(reviewFor(result, 473), "lineage").contains("#475"));
    }

    @Test void thereIsNoSentenceWhenNoPathIsShared() throws Exception {
        var events = List.of(proposal(473, "round-473", "proposals/concordia-a.md"),
                proposal(475, "round-475", "proposals/concordia-b.md"));
        var requests = new ArrayList<String>();
        var result = new AgendaFollowingReview(
                evidence(requests, "proposals/concordia-a.md", "proposals/concordia-b.md"))
                .cycle(gateway(events, null));
        assertEquals("", Advisory.value(reviewFor(result, 475), "lineage"), result.toString());
        assertEquals("", Advisory.value(reviewFor(result, 473), "lineage"), result.toString());
    }

    /** A single round is never related to itself, however many times it is re-read. */
    @Test void aSingleRoundIsNeverRelatedToItself() throws Exception {
        String path = "proposals/concordia-only.md";
        var events = List.of(proposal(475, "round-475", path));
        var result = new AgendaFollowingReview(evidence(new ArrayList<>(), path)).cycle(gateway(events, null));
        assertEquals("", Advisory.value(reviewFor(result, 475), "lineage"), result.toString());
    }

    // ----- cost and read-only -----

    /**
     * Lineage adds no ledger query: it reuses the agenda events the cycle already read. The
     * gateway counts its own reads, so a second query would show up here.
     */
    @Test void lineageAddsNoLedgerQueryBeyondTheCyclesOwnAgendaRead() throws Exception {
        String shared = "proposals/concordia-shared.md";
        var withRelation = List.of(proposal(473, "round-473", shared), proposal(475, "round-475", shared));
        var withReads = new java.util.concurrent.atomic.AtomicInteger();
        new AgendaFollowingReview(evidence(new ArrayList<>(), shared)).cycle(gateway(withRelation, withReads));
        // The same cycle shape with no relation available.
        var withoutRelation = List.of(proposal(473, "round-473", "proposals/concordia-a.md"),
                proposal(475, "round-475", "proposals/concordia-b.md"));
        var withoutReads = new java.util.concurrent.atomic.AtomicInteger();
        new AgendaFollowingReview(evidence(new ArrayList<>(), "proposals/concordia-a.md", "proposals/concordia-b.md"))
                .cycle(gateway(withoutRelation, withoutReads));
        assertEquals(withoutReads.get(), withReads.get(),
                "computing lineage must not add a ledger read");
    }

    /**
     * Zero extra GitHub requests, as a BASELINE COMPARISON.
     *
     * <p>Two rounds pinning the same path are related; the same two rounds with that path renamed
     * on one side are not. Both pin exactly one file each, so the evidence work is the same shape
     * either way and the request COUNT is directly comparable. Lineage reads pins that are already
     * decoded, so it must add nothing.
     */
    @Test void lineageAddsNoGitHubRequest() throws Exception {
        String shared = "proposals/concordia-shared.md";
        var withRequests = new ArrayList<String>();
        new AgendaFollowingReview(evidence(withRequests, shared))
                .cycle(gateway(List.of(proposal(473, "round-473", shared), proposal(475, "round-475", shared)), null));
        // The no-relation baseline: same two rounds, same one-file-each shape, different paths.
        var withoutRequests = new ArrayList<String>();
        new AgendaFollowingReview(evidence(withoutRequests, "proposals/concordia-a.md", "proposals/concordia-b.md"))
                .cycle(gateway(List.of(proposal(473, "round-473", "proposals/concordia-a.md"),
                        proposal(475, "round-475", "proposals/concordia-b.md")), null));
        assertEquals(withoutRequests.size(), withRequests.size(),
                "a relation must not change the request count: with=" + withRequests + " without=" + withoutRequests);
        // And nothing lineage-specific was fetched: only pinned tree and blob evidence.
        assertTrue(withRequests.stream().allMatch(path -> path.contains("/git/trees/") || path.contains("/git/blobs/")),
                "lineage must fetch nothing of its own: " + withRequests);
        // Specifically, no pull-request, file-list or commit endpoint was touched.
        assertTrue(withRequests.stream().noneMatch(path -> path.contains("/pulls/")), withRequests.toString());
        assertTrue(withRequests.stream().noneMatch(path -> path.endsWith("/files")), withRequests.toString());
    }

    // ----- narration -----

    /**
     * The sentence reaches the demo narration, once, and is deduplicated like every other line
     * while it has not changed.
     */
    @Test void theNarrationSpeaksTheSentenceOnceWhileItIsUnchanged() throws Exception {
        var output = new ByteArrayOutputStream();
        var demo = new DemoLog("Reviewer", true, false,
                new PrintStream(output, true, StandardCharsets.UTF_8));
        String shared = "proposals/concordia-shared.md";
        var events = List.of(proposal(473, "round-473", shared), proposal(475, "round-475", shared));
        var following = new AgendaFollowingReview(evidence(new ArrayList<>(), shared));
        var gateway = gateway(events, null);
        ReviewerNarration.report(demo, following.cycle(gateway));
        String first = output.toString(StandardCharsets.UTF_8);
        assertTrue(first.contains("#473"), first);
        assertTrue(first.contains("also pinned"), first);
        assertTrue(first.contains("still an ordinary proposal"), first);
        long stated = first.lines().filter(line -> line.contains("also pinned")).count();
        assertEquals(2, stated, "one sentence per related round:\n" + first);
        // A second identical cycle restates nothing.
        output.reset();
        ReviewerNarration.report(demo, following.cycle(gateway));
        String second = output.toString(StandardCharsets.UTF_8);
        assertFalse(second.contains("also pinned"), "an unchanged relation must not be restated:\n" + second);
    }

    /**
     * FINDING 3. A newly related proposal must not make an UNCHANGED round reprint
     * "Re-evaluating ... Result: ...", because the verdict did not move. The sentence prints once
     * on its own; the evaluation stays silent.
     */
    @Test void aNewRelationPrintsTheSentenceWithoutReEvaluatingTheUnchangedRound() throws Exception {
        var output = new ByteArrayOutputStream();
        var demo = new DemoLog("Reviewer", true, false,
                new PrintStream(output, true, StandardCharsets.UTF_8));
        String shared = "proposals/concordia-shared.md";
        // Both cycles carry TWO rounds, so both take the merged multi-round path and the dedup key
        // is built from the same fields each time. (The single-round path sets rule_contract_id on
        // the result and the merged path does not, so mixing the two would change the key for a
        // reason unrelated to lineage and would not test anything about it.) Round 476 is inert
        // filler pinning its own path; 475 is the round under test.
        var events = new ArrayList<EventOuterClass.CreatedEvent>();
        events.add(proposal(475, "round-475", shared));
        events.add(proposal(476, "round-476", "proposals/concordia-filler.md"));
        var following = new AgendaFollowingReview(
                evidence(new ArrayList<>(), shared, "proposals/concordia-filler.md"));
        var gateway = new Reviewer.LedgerRuleGateway() {
            public List<Reviewer.EffectiveRule> activeRules() {
                return List.of(new Reviewer.EffectiveRule("rule-1", "architecture-review", 1,
                        List.of(new Advisory.Clause("criterion", "anchor", "hello immutable evidence",
                                "conflict", "forbidden"))));
            }
            public List<EventOuterClass.CreatedEvent> agendaEvents() { return List.copyOf(events); }
            public String roundOutcome(IntegratedAgendaSnapshot agenda) { return "PENDING"; }
        };
        ReviewerNarration.report(demo, following.cycle(gateway));
        String first = output.toString(StandardCharsets.UTF_8);
        assertTrue(first.contains("Evaluating proposal PR #475"), first);
        assertFalse(first.contains("also pinned"), "no relation yet:\n" + first);
        // Cycle 2: a NEW proposal appears that shares 475's path. 475's verdict is unchanged.
        output.reset();
        events.add(proposal(473, "round-473", shared));
        ReviewerNarration.report(demo, following.cycle(gateway));
        String second = output.toString(StandardCharsets.UTF_8);
        // The relation is stated for 475 ...
        assertTrue(second.contains("other proposal #473"), second);
        // ... and 475's evaluation is NOT reprinted, because nothing about it changed. This is the
        // finding: with lineage in the dedup key, this line appeared and falsely implied the
        // evaluation had moved.
        assertFalse(second.contains("Re-evaluating proposal PR #475"),
                "an unchanged verdict must not be restated as a re-evaluation:\n" + second);
        // Nor is the inert round restated.
        assertFalse(second.contains("Re-evaluating proposal PR #476"), second);
        // The newly appeared round 473 is itself evaluated for the first time, which is correct.
        assertTrue(second.contains("Evaluating proposal PR #473"), second);
    }

    @Test void theNarrationSaysNothingAboutLineageWhenThereIsNoRelation() throws Exception {
        var output = new ByteArrayOutputStream();
        var demo = new DemoLog("Reviewer", true, false,
                new PrintStream(output, true, StandardCharsets.UTF_8));
        var events = List.of(proposal(475, "round-475", "proposals/concordia-only.md"));
        var result = new AgendaFollowingReview(evidence(new ArrayList<>(), "proposals/concordia-only.md"))
                .cycle(gateway(events, null));
        ReviewerNarration.report(demo, result);
        String printed = output.toString(StandardCharsets.UTF_8);
        assertFalse(printed.contains("also pinned"), printed);
        // The ordinary evaluation still happened, so the absence is of lineage only.
        assertTrue(printed.contains("Result:"), printed);
    }

    /** The sentence never carries a file path, so source-controlled text cannot reach the room. */
    @Test void theSentenceCarriesNoFilePath() throws Exception {
        String shared = "proposals/secret-internal-name.md";
        var events = List.of(proposal(473, "round-473", shared), proposal(475, "round-475", shared));
        var result = new AgendaFollowingReview(evidence(new ArrayList<>(), shared)).cycle(gateway(events, null));
        String sentence = Advisory.value(reviewFor(result, 475), "lineage");
        assertFalse(sentence.contains("secret-internal-name"), sentence);
        assertFalse(sentence.contains(shared), sentence);
    }

    /**
     * Both sides run the SAME helper over the paths each can see, so a shared fixture yields the
     * same relation set. This is the one-helper claim, asserted rather than assumed.
     */
    @Test void theReviewerAndIntakeComputeTheSameRelationFromTheSamePaths() {
        var receipts = List.of(new SourceLineage.Receipt(473, "round-473", true, Set.of("proposals/shared.md")));
        // Intake side: paths from a collector FilePin list.
        var intakePaths = SourceLineage.paths(List.of(
                new SourceEvidence.FilePin("proposals/shared.md", "modified", "a".repeat(40), "")));
        // Reviewer side: paths from the decoded ledger pin.
        var reviewerPaths = Set.of("proposals/shared.md");
        assertEquals(intakePaths, reviewerPaths);
        var fromIntake = SourceLineage.relations(475, intakePaths, receipts);
        var fromReviewer = SourceLineage.relations(475, reviewerPaths, receipts);
        assertEquals(fromIntake.relations(), fromReviewer.relations());
        assertEquals(fromIntake.more(), fromReviewer.more());
    }
}
