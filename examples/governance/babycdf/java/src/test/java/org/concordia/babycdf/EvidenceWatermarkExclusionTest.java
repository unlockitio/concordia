// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandServiceOuterClass;
import com.daml.ledger.api.v2.EventOuterClass;
import com.daml.ledger.api.v2.ValueOuterClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * R3: the watermark exclusion must be observable, so removing it must fail a test.
 *
 * <p>Watermark skipping is active ONLY for an unrestricted cycle
 * ({@code if(!drain&&restriction==null)} at {@code SourceOpenerScheduler.java:531}), so a batch
 * cannot observe it: a batch re-collects every chunk source unconditionally. These tests therefore
 * run {@code automaticCycle(null)}.
 *
 * <p>The collection journal persists to disk ({@code SourceCollectionJournal.persist}, atomic move
 * under the journal directory), so a watermark written in one cycle is visible to the next scheduler
 * instance over the same journal path. The catalogue {@code updated_at} is held CONSTANT across the
 * cycles, which is what makes a wrongly written watermark decisive: with an unchanged timestamp, a
 * watermarked source is skipped entirely and costs zero requests on the next cycle.
 */
class EvidenceWatermarkExclusionTest {
    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    private static final String PKG = "a".repeat(64);
    /** Constant catalogue timestamp, so "unchanged" depends purely on the watermark. */
    private static final Instant UPDATED = Instant.parse("2026-11-21T00:00:00Z");

    @org.junit.jupiter.api.io.TempDir Path root;

    private static String head(long number) { return String.format("%040x", 0x7EAD0000L + number); }
    private static String blob(long number) { return String.format("%040x", 0xB10BL + number); }
    /**
     * An INELIGIBLE changed-file path, deliberately.
     *
     * <p>The source is still COLLECTED completely, which is what records a collection watermark, but
     * it produces no ready pin and therefore no queue row. That keeps these cycles free of the
     * single-writer revalidation rule: a {@code queued} row left by one cycle makes the next
     * scheduler instance over the same journal fail with "queued evidence needs collector
     * revalidation", which would mask the watermark behaviour under test.
     */
    private static String sourcePath(long number) { return "docs/unrelated-" + number + ".txt"; }

    private static long subjectOf(String target) {
        var matcher = java.util.regex.Pattern.compile("/(?:pulls|issues)/(\\d+)").matcher(target);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : 0L;
    }

    private static EventOuterClass.CreatedEvent credential(long number) throws Exception {
        return credential(number, UPDATED);
    }

    private static EventOuterClass.CreatedEvent credential(long number, Instant updated) throws Exception {
        var observation = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + number, "Subject " + number,
                SourceObservation.hash("body"), "open", updated, updated, null, "", false,
                SourceObservation.hash("body"), false);
        var wire = observation(observation);
        return EventOuterClass.CreatedEvent.newBuilder().setContractId("credential-" + number)
                .addSignatories("opener").setCreateArguments(record("opener",
                        ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                        "repo", text(SourceEvidenceCollector.REPO), "observation", wire,
                        "version", integer(1),
                        "fingerprint", text(SourceCatalogueDigest.digest(wire.getRecord())),
                        "previousDigest", SourceOpenerLedger.none()).getRecord()).build();
    }

    /** Healthy per-subject evidence, with chosen subjects failing, recording every request. */
    private SourceEvidenceCollector collector(Map<Long, IOException> failures, List<String> seen) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            long subject = subjectOf(requested);
            var failure = failures.get(subject);
            if (failure != null) throw failure;
            String body;
            if (requested.contains("/trees/")) {
                String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = heads.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + sourcePath(owner)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            } else if (requested.endsWith("/files"))
                body = "[{\"filename\":\"" + sourcePath(subject) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(subject) + "\"}]";
            else if (requested.endsWith("/comments")) body = OpenerClassificationIsolationTest.openingVoteComments(subject);
            else if (requested.endsWith("/events")) body = "[]";
            else if (requested.contains("/commits"))
                body = "{\"sha\":\"" + head(subject)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"" + UPDATED + "\","
                    + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                    + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(subject) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    /** Runs ONE unrestricted cycle over the given journal, then releases the journal. */
    private List<String> cycle(List<Long> catalogued, Map<Long, IOException> failures,
            Path journal, List<String> seen, SourceEvidenceCollector reused) throws Exception {
        return cycle(catalogued, failures, journal, seen, reused, UPDATED);
    }

    private List<String> cycle(List<Long> catalogued, Map<Long, IOException> failures,
            Path journal, List<String> seen, SourceEvidenceCollector reused, Instant updated) throws Exception {
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : catalogued) rows.add(credential(number, updated));
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
                return entity.equals("SourceObservationCredential") ? rows : List.of();
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) { }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal,
                r -> { }, (p, m, e) -> List.of(), false);
        var logs = new ArrayList<String>();
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
             var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(
                    reused != null ? reused : collector(failures, seen), ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);
            scheduler.automaticCycle(null);
        }
        return logs;
    }

    private static List<String> failureLines(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence failed")).toList();
    }

    /**
     * ROLE: a source that fails after an earlier SUCCESS is never watermarked, so it is re-collected.
     *
     * <p>Three unrestricted cycles over ONE persisted journal with ONE reused collector:
     * <ol>
     *   <li>cycle 1: both sources succeed, so both are watermarked;</li>
     *   <li>cycle 2: source 2002 fails, while the collector still holds its COMPLETE batch from
     *       cycle 1, so the watermark site can reach a stale complete batch for it;</li>
     *   <li>cycle 3: nothing fails. 2002 must be re-collected.</li>
     * </ol>
     *
     * <p>In cycle 3 the catalogue timestamp is unchanged, so 2001 (legitimately watermarked in
     * cycle 1) is skipped and costs zero requests. If cycle 2 had wrongly watermarked 2002 from its
     * stale batch, 2002 would be skipped too and the cycle would issue no requests at all. The
     * assertion is therefore sharp: 2002 is requested, 2001 is not.
     */
    @Test void aSourceFailingAfterAnEarlierSuccessIsNotWatermarkedAndIsRecollected() throws Exception {
        var catalogued = List.of(2001L, 2002L);
        Path journal = Files.createDirectory(root.resolve("stale")).toRealPath();
        var failures = new HashMap<Long, IOException>();
        var seen = new ArrayList<String>();
        // ONE collector across the cycles, so cycle 1's complete batch survives into cycle 2 and is
        // still reachable at the watermark site after 2002 fails. That stale batch is precisely what
        // makes the exclusion load-bearing.
        var shared = collector(failures, seen);

        // Cycle 1: healthy. Both sources are collected, so both are watermarked.
        var first = cycle(catalogued, failures, journal, seen, shared);
        assertTrue(failureLines(first).isEmpty(), first.toString());
        assertNotNull(shared.lastProposalBatch(2002L), "cycle 1 must cache a complete batch for 2002");

        // Control: with both watermarked and no failure, a repeat cycle costs zero requests. This
        // proves watermark skipping is genuinely active over this persisted journal.
        var repeatSeen = new ArrayList<String>();
        cycle(catalogued, failures, journal, repeatSeen, shared);
        assertTrue(repeatSeen.stream().noneMatch(target -> subjectOf(target) > 0),
                "a healthy repeat cycle must skip both watermarked sources: " + repeatSeen);

        // Cycle 2: the catalogue timestamp moves, so both are re-read; 2002 now fails while its
        // stale complete batch from cycle 1 is still cached in the shared collector.
        failures.put(2002L, new ConnectException("connect refused"));
        var second = cycle(catalogued, failures, journal, new ArrayList<>(), shared, UPDATED.plusSeconds(60));
        assertEquals(1, failureLines(second).size(), second.toString());
        assertTrue(failureLines(second).getFirst().contains("subject=2002"), failureLines(second).toString());
        assertNotNull(shared.lastProposalBatch(2002L),
                "the stale batch must still be reachable, which is what makes the exclusion load-bearing");

        // Cycle 3: nothing fails, same moved timestamp as cycle 2. 2001 succeeded in cycle 2 and is
        // watermarked at that timestamp, so it must be skipped. 2002 failed, so if the exclusion had
        // not held it back it would ALSO be watermarked at that timestamp and skipped here.
        failures.clear();
        var thirdSeen = new ArrayList<String>();
        cycle(catalogued, failures, journal, thirdSeen, null, UPDATED.plusSeconds(60));

        assertTrue(thirdSeen.stream().anyMatch(target -> subjectOf(target) == 2002L),
                "a source whose evidence failed must not have been watermarked, so it is re-collected: "
                        + thirdSeen);
        assertFalse(thirdSeen.stream().anyMatch(target -> subjectOf(target) == 2001L),
                "the source that succeeded is watermarked and must be skipped, which is what makes the "
                        + "2002 assertion above decisive rather than vacuous: " + thirdSeen);
    }

    /**
     * ROLE: a failed cycle holds back the SHARED manifest watermark, so every proposal is re-read.
     *
     * <p>Established empirically, and it is a stronger guarantee than the per-source exclusion
     * alone. Holding the manifest watermark back keeps {@code manifestChanged} true on the next
     * cycle, and {@code if(manifestChanged)unchanged.removeAll(proposals)}
     * ({@code SourceOpenerScheduler.java:544}) then voids EVERY per-source proposal watermark. So
     * after a cycle with any evidence failure, both the failed and the successful sources are
     * re-collected: nothing can hide behind a stale watermark.
     *
     * <p>This also explains why the per-source exclusion is belt-and-braces for proposals in an
     * unrestricted cycle: the manifest guard already forces a re-read. The per-source exclusion
     * still matters for the milestone watermark and for a cycle whose manifest digest is unchanged.
     */
    @Test void aFailedCycleHoldsBackTheManifestWatermarkSoEveryProposalIsReRead() throws Exception {
        var catalogued = List.of(2001L, 2002L);
        Path journal = Files.createDirectory(root.resolve("manifest")).toRealPath();
        var failures = new HashMap<Long, IOException>();
        failures.put(2002L, new ConnectException("refused"));

        var logs = cycle(catalogued, failures, journal, new ArrayList<>(), null);
        assertEquals(1, failureLines(logs).size(), logs.toString());

        // Next cycle: BOTH are re-read, because the manifest watermark did not advance.
        failures.clear();
        var nextSeen = new ArrayList<String>();
        cycle(catalogued, failures, journal, nextSeen, null);
        assertTrue(nextSeen.stream().anyMatch(target -> subjectOf(target) == 2002L),
                "the failed source must be retried: " + nextSeen);
        assertTrue(nextSeen.stream().anyMatch(target -> subjectOf(target) == 2001L),
                "a held-back manifest watermark voids every proposal watermark: " + nextSeen);
    }

    /**
     * ROLE: a fully healthy cycle DOES advance the watermarks, so the next cycle skips its sources.
     *
     * <p>The control for the test above. Without it, "everything was re-read" could just mean
     * watermarking never works, rather than that the failure held it back.
     */
    @Test void aHealthyCycleAdvancesTheWatermarksAndTheNextCycleSkips() throws Exception {
        var catalogued = List.of(2001L, 2002L);
        Path journal = Files.createDirectory(root.resolve("healthy")).toRealPath();

        var logs = cycle(catalogued, new HashMap<>(), journal, new ArrayList<>(), null);
        assertTrue(failureLines(logs).isEmpty(), logs.toString());

        var nextSeen = new ArrayList<String>();
        cycle(catalogued, new HashMap<>(), journal, nextSeen, null);
        assertTrue(nextSeen.stream().noneMatch(target -> subjectOf(target) > 0),
                "a healthy cycle must watermark both sources, so the next cycle costs zero requests: "
                        + nextSeen);
    }
}
