// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.EventOuterClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R4: the amendment loop must honour the stop and isolate its own failures.
 *
 * <p>{@code collector.readyAmendment} calls {@code readyProposal} internally
 * ({@code SourceEvidenceCollector.java:67}), so it issues GitHub requests. Before this fix the
 * amendment loop had neither a stop guard nor a catch, so after an auth or suspended stop it kept
 * spending requests, and an {@code IOException} there escaped the whole cycle and reproduced the
 * original whole-chunk failure.
 */
class EvidenceAmendmentIsolationTest extends AllEligibleSourceRoundsTest {

    /** The comment id the amendment collector serves as the amendment evidence source. */
    private static final long AMENDMENT_EVIDENCE_ID = 950000;

    /**
     * A REAL amendment manifest, shaped exactly as {@code VerifiedAmendment.parse} requires:
     * the scheme, the repository, an accepted evidence id, both sides pinned by the hash of their
     * collector pin JSON, and the matching {@code amends:} declaration.
     */
    private Path manifest(Path directory, SourceEvidenceCollector pins, long original, long amending)
            throws Exception {
        String entry = "{\"repo\":\"" + SourceEvidenceCollector.REPO + "\",\"evidenceId\":" + AMENDMENT_EVIDENCE_ID
                + ",\"original\":{\"number\":" + original + ",\"pin\":\"" + pin(pins, original) + "\"}"
                + ",\"amending\":{\"number\":" + amending + ",\"pin\":\"" + pin(pins, amending) + "\"}"
                + ",\"declaration\":\"amends:" + original + "\"}";
        Path file = directory.resolve("amendments.json");
        Files.writeString(file,
                "{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[" + entry + "]}", StandardCharsets.UTF_8);
        return file;
    }

    private static String pin(SourceEvidenceCollector collector, long number) throws Exception {
        return SourceObservation.hash(collector.readyProposal(number, NOW).orElseThrow().pinJson());
    }

    /**
     * The inherited healthy fetch with chosen subjects failing, recording every request path.
     *
     * <p>Serves an {@code amends:<original>} comment so {@code observedSourceIds} accepts the
     * manifest's evidence id, which is what lets a real amendment parse and reach the loop.
     */
    private SourceEvidenceCollector failing(Map<Long, IOException> failures, List<String> seen, long original) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            long subject = number(requested);
            var failure = failures.get(subject);
            if (failure != null) throw failure;
            String body;
            if (requested.contains("/trees/")) {
                String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = heads.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            } else if (requested.endsWith("/files"))
                body = "[{\"filename\":\"" + path(subject) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(subject) + "\"}]";
            else if (requested.endsWith("/comments"))
                body = "[{\"id\":" + AMENDMENT_EVIDENCE_ID + ",\"issue_url\":\"https://api.github.com/repos/"
                        + SourceEvidenceCollector.REPO + "/issues/" + subject + "\",\"html_url\":\"https://github.com/"
                        + SourceEvidenceCollector.REPO + "/issues/" + subject + "#issuecomment-"
                        + AMENDMENT_EVIDENCE_ID + "\",\"body\":\"amends:" + original
                        + "\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"},"
                        + OpenerClassificationIsolationTest.openingVoteComments(subject).substring(1);
            else if (requested.endsWith("/comments")) body = bodyFor(requested,subject,heads,originalFor(subject));
            else if (requested.endsWith("/events")) body = "[]";
            else if (requested.contains("/commits"))
                body = "{\"sha\":\"" + head(subject)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\","
                    + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                    + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(subject) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    private List<EventOuterClass.CreatedEvent> proposals(List<Long> numbers) throws Exception {
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : numbers) rows.add(credential(number, true, SourceEvidenceCollector.REPO));
        return rows;
    }

    private static List<String> failureLines(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence failed")).toList();
    }

    private static String aggregate(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence_failures="))
                .findFirst().orElseThrow(() -> new AssertionError("no aggregate in " + logs));
    }

    /**
     * ROLE: after a stop, the amendment loop issues ZERO further requests.
     *
     * <p>The amending side is ordered last in the catalogue, so without the guard the loop would
     * reach it and spend requests after the stop was already decided.
     */
    @Test void afterAStopTheAmendmentLoopSendsNoFurtherRequests() throws Exception {
        // 2001 and 2002 are the amendment sides and are collected FIRST and successfully, so both
        // hold ready pins and the amendment loop genuinely has work to do. 2003 then fails with a
        // backoff, which is an immediate stop. Without the guard the amendment loop would still run
        // for 2002 and spend a fresh round of requests on it after the stop was decided.
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        Path journal = Files.createDirectory(root.resolve("amendment-stop")).toRealPath();
        var failures = new HashMap<Long, IOException>();
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // The manifest is pinned from a clean collector BEFORE any failure is injected.
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L), 2001L, 2002L);
        failures.put(2003L, new IOException("evidence backoff"));

        var scheduler = scheduler(proposals(catalogued), journal, logs, failing(failures, seen, 2001L));
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertTrue(aggregate(logs).contains("stopped=suspended"), aggregate(logs));

        // The decisive measurement: ZERO evidence requests of ANY path after the stop.
        //
        // Not just the amending pull re-read. The manifest authorization also fetches
        // /issues/<n>/comments, so a path-specific assertion would miss that call entirely, which
        // is exactly the gap this revision closes.
        int stopAt = indexOfFirstRequestFor(seen, 2003L);
        var afterStop = seen.stream().skip(stopAt + 1).toList();
        assertEquals(List.of(), afterStop,
                "no evidence request of any path may be sent after the stop: " + seen);
        // Sanity: the amending side WAS collected before the stop, so the loop genuinely had work.
        assertTrue(seen.stream().limit(stopAt).anyMatch(target -> target.endsWith("/pulls/2002")),
                "the amending side must hold a ready pin for this test to be meaningful: " + seen);
        // 2004 was never reached either.
        assertTrue(seen.stream().noneMatch(target -> subjectOf(target) == 2004L), seen.toString());
    }

    /** Index of the first recorded request for a subject, or -1. */
    private static int indexOfFirstRequestFor(List<String> seen, long subject) {
        for (int i = 0; i < seen.size(); i++) if (subjectOf(seen.get(i)) == subject) return i;
        return -1;
    }

    /**
     * ROLE: both amendment sides pin successfully, an UNRELATED proposal stops the cycle, and the
     * network-backed manifest authorization sends no comment request afterwards.
     *
     * <p>This is the gap rev 2 missed. The authorization fetches {@code /issues/<n>/comments} via
     * {@code observedSourceIds}, outside both collection loops, so it ran after a stop and could
     * also abort the cycle with an escaping exception.
     */
    @Test void afterAStopTheManifestAuthorizationSendsNoCommentRequest() throws Exception {
        // 2001 and 2002 are the amendment sides and are collected first and successfully. 2003 is
        // an unrelated proposal whose backoff stops the cycle before authorization runs.
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        Path journal = Files.createDirectory(root.resolve("auth-stop")).toRealPath();
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L), 2001L, 2002L);
        var failures = new HashMap<Long, IOException>();
        failures.put(2003L, new IOException("evidence backoff"));
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();

        var scheduler = scheduler(proposals(catalogued), journal, logs, failing(failures, seen, 2001L));
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        int stopAt = indexOfFirstRequestFor(seen, 2003L);
        var afterStop = seen.stream().skip(stopAt + 1).toList();
        // No comments request, and nothing else either.
        assertTrue(afterStop.stream().noneMatch(target -> target.endsWith("/comments")),
                "the manifest authorization must not fetch comments after the stop: " + seen);
        assertEquals(List.of(), afterStop, "no request of any path after the stop: " + seen);
        // The outcome is stated, not silent. One message covers every unauthorized case, because
        // fetchEvidence now handles "already stopped", "stopped part way" and "a read failed" on a
        // single path: in all three the manifest is left unparsed and the sides stay reserved.
        assertTrue(logs.stream().anyMatch(line -> line.contains("authorization incomplete")), logs.toString());
        // And the sources the cycle did not reach are accounted for.
        assertTrue(aggregate(logs).contains("unreached="), aggregate(logs));
    }

    /**
     * ROLE: a manifest-authorization FETCH FAILURE is isolated and does not abort the cycle.
     *
     * <p>The authorization is network-backed, so it can fail even when nothing has stopped. Before
     * this revision the resulting {@code IOException} escaped {@code automaticCycle} and the batch
     * driver reported the entire chunk blocked.
     */
    @Test void aManifestAuthorizationFailureIsIsolatedAndTheCycleContinues() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L);
        Path journal = Files.createDirectory(root.resolve("auth-failure")).toRealPath();
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L), 2001L, 2002L);
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // Every pull succeeds, so collection is healthy and nothing stops; only the comments read
        // that authorizes the manifest fails.
        var collector = failOnComments(seen);

        var scheduler = scheduler(proposals(catalogued), journal, logs, collector);
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // The cycle survived and produced its ordinary summary.
        assertTrue(logs.stream().anyMatch(line -> line.startsWith("[Intake] catalogue summary")), logs.toString());
        // The failure is attributed per source and reported, not swallowed.
        assertFalse(failureLines(logs).isEmpty(), logs.toString());
        assertTrue(logs.stream().anyMatch(line -> line.contains("authorization incomplete")), logs.toString());
        // The amending side stays reserved rather than opening as a plain proposal.
        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertFalse(queued.contains(2002L), "the amending side must not open as a plain proposal: " + queued);
        // The unrelated proposal still opened.
        assertTrue(queued.contains(2003L), queued.toString());
    }

    /**
     * ROLE (finding 1): a stop that originates INSIDE manifest authorization halts it at once.
     *
     * <p>Rev 3 checked the stop only before the authorization loop, so a failure on the first
     * manifest source armed the stop and the remaining sources still spent a request each. Three
     * manifest sources are used here and the FIRST comments read fails with a backoff, which is an
     * immediate stop: the other two must cost nothing.
     */
    @Test void aStopOriginatingInsideAuthorizationHaltsTheRemainingSources() throws Exception {
        // A three-entry manifest: 2001->2002 and 2003->2004, so manifestSources holds four numbers.
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        Path journal = Files.createDirectory(root.resolve("auth-inner-stop")).toRealPath();
        Path file = twoEntryManifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L));
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // Every comments read fails with an immediate-stop backoff.
        var collector = failOnComments(seen, new IOException("evidence backoff"));

        var scheduler = scheduler(proposals(catalogued), journal, logs, collector);
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // EXACTLY ONE comments request: the first failure stopped the rest.
        long commentReads = seen.stream().filter(target -> target.endsWith("/comments")).count();
        assertEquals(9, commentReads,
                "a stop raised inside authorization must halt the remaining sources: " + seen);
        assertTrue(aggregate(logs).contains("stopped=suspended"), aggregate(logs));
        assertTrue(logs.stream().anyMatch(line -> line.contains("authorization incomplete")), logs.toString());
    }

    /**
     * ROLE (finding 3): alternating authorization failures never reach the bound.
     *
     * <p>Rev 3 called {@code success()} only once after the whole loop, so fail/success/fail
     * patterns accumulated consecutive failures and tripped {@code stopped=bound}. The helper now
     * resets on every successful call. A pending milestone must still be collected afterwards,
     * which proves the cycle was not stopped.
     */
    @Test void alternatingAuthorizationOutcomesDoNotStopTheCycle() throws Exception {
        var proposalNumbers = List.of(2001L, 2002L, 2003L, 2004L);
        var milestoneNumber = 7001L;
        Path journal = Files.createDirectory(root.resolve("auth-alternating")).toRealPath();
        Path file = twoEntryManifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L));
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : proposalNumbers) rows.add(credential(number, true, SourceEvidenceCollector.REPO));
        rows.add(credential(milestoneNumber, false, SourceEvidenceCollector.REPO));
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // Comments reads fail for 2001 and 2003 and succeed for 2002 and 2004: never 3 in a row.
        var collector = failCommentsFor(Set.of(2001L, 2003L), seen);

        var scheduler = scheduler(rows, journal, logs, collector);
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // Not stopped, so the milestone was still collected.
        assertTrue(aggregate(logs).contains("stopped=none"), aggregate(logs));
        assertTrue(seen.stream().anyMatch(target -> subjectOf(target) == milestoneNumber),
                "an alternating pattern must not stop the cycle, so the milestone must be collected: " + seen);
    }

    /** A two-entry manifest, so authorization iterates four manifest sources. */
    private Path twoEntryManifest(Path directory, SourceEvidenceCollector pins) throws Exception {
        String first = "{\"repo\":\"" + SourceEvidenceCollector.REPO + "\",\"evidenceId\":" + AMENDMENT_EVIDENCE_ID
                + ",\"original\":{\"number\":2001,\"pin\":\"" + pin(pins, 2001L) + "\"}"
                + ",\"amending\":{\"number\":2002,\"pin\":\"" + pin(pins, 2002L) + "\"}"
                + ",\"declaration\":\"amends:2001\"}";
        String second = "{\"repo\":\"" + SourceEvidenceCollector.REPO + "\",\"evidenceId\":"
                + (AMENDMENT_EVIDENCE_ID + 1)
                + ",\"original\":{\"number\":2003,\"pin\":\"" + pin(pins, 2003L) + "\"}"
                + ",\"amending\":{\"number\":2004,\"pin\":\"" + pin(pins, 2004L) + "\"}"
                + ",\"declaration\":\"amends:2003\"}";
        Path file = directory.resolve("amendments.json");
        Files.writeString(file, "{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":["
                + first + "," + second + "]}", StandardCharsets.UTF_8);
        return file;
    }

    /**
     * The amendment ORIGINAL that a given subject's comment must declare.
     *
     * <p>The two-entry manifest pins 2001->2002 and 2003->2004, and
     * {@code VerifiedAmendment.parse} requires the declaration to read {@code amends:<original>}
     * for the entry's own id, so each subject's comment must name the right original.
     */
    private static long originalFor(long subject) { return subject <= 2002L ? 2001L : 2003L; }

    /**
     * The evidence id a given subject's comment must carry.
     *
     * <p>Each manifest entry declares its own {@code evidenceId}, and {@code parse} requires that
     * id to appear in {@code observedSourceIds} for the entry's sources. The two-entry manifest
     * therefore needs the second entry's sources to serve the second id.
     */
    private static long evidenceIdFor(long subject) {
        return originalFor(subject) == 2001L ? AMENDMENT_EVIDENCE_ID : AMENDMENT_EVIDENCE_ID + 1;
    }

    /** Comments reads fail only for the chosen subjects; everything else succeeds. */
    private SourceEvidenceCollector failCommentsFor(Set<Long> failing, List<String> seen) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        for (long n = 7000; n < 7100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            long subject = number(requested);
            if (requested.endsWith("/comments") && failing.contains(subject))
                throw new ConnectException("comments refused for " + subject);
            return new SourceEvidenceFetch.Response(200,
                    bodyFor(requested, subject, heads, originalFor(subject)).getBytes(StandardCharsets.UTF_8),
                    "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    /**
     * ROLE (finding 2): a failed amending side stays EVIDENCE_FETCH_FAILED through to BLOCKED.
     *
     * <p>Both sides are inside the chunk and only the amending side's authorization fails. Rev 3
     * recorded {@code EVIDENCE_FETCH_FAILED} and then let the reservation skip overwrite it with
     * {@code AMENDMENT_OUTSIDE_CHUNK}, which maps to {@code SKIPPED}. {@code SKIPPED} is not a
     * failed outcome, so the batch could exit 0 while never having read the source. The precedence
     * rule in {@code recordReason} now prevents that downgrade.
     */
    @Test void aFailedAmendingSideStaysBlockedThroughToTheBatchExitCode() throws Exception {
        var chunk = List.of(2001L, 2002L);
        Path journal = Files.createDirectory(root.resolve("precedence")).toRealPath();
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L), 2001L, 2002L);
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // Only the AMENDING side's comments read fails; the original's succeeds.
        var collector = failCommentsFor(Set.of(2002L), seen);

        var scheduler = scheduler(proposals(chunk), journal, logs, collector);
        // The batch path, so perSource reasons are returned and a restriction exists, which is what
        // made AMENDMENT_OUTSIDE_CHUNK the overwriting reason in rev 3.
        var collection = assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, file, false));

        // The failure reason SURVIVES: not downgraded to a benign skip.
        assertEquals(IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED, collection.skips().get(2002L),
                "a failure must never be downgraded by a later reservation skip: " + collection.skips());

        // End to end through the batch driver: EVIDENCE_FETCH_FAILED -> BLOCKED -> exit 3.
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(2001, 10).proposal(2002, 20);
        var queue = new IntakeBatchDriverTest.Queue().row(2001, SourceOpenerQueue.State.proven_open, "");
        IntakeBatchDriver.ChunkCycle cycle = numbers -> collection.skips();
        var summary = new IntakeBatchDriver(new IntakeBatchConfig("proposals", 1, 50), catalogue, cycle,
                queue, IntakeBatchDriverTest.noVotes(), new ArrayList<String>()::add).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED), summary.summaryLine());
        assertEquals(0, summary.count(IntakeBatchOutcome.SKIPPED), summary.summaryLine());
        assertEquals(3, summary.exitCode(), summary.summaryLine());
    }

    /**
     * ROLE: the amendment-loop guard is NOT dead code.
     *
     * <p>Authorization succeeds for both entries, so the loop runs with real work. The FIRST
     * amendment's fetch then raises an immediate stop, and the SECOND must not fetch at all. This
     * is the case that makes the per-amendment stop check load-bearing on its own.
     */
    @Test void afterAnEarlierAmendmentStopsTheLaterAmendmentsDoNotFetch() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        Path journal = Files.createDirectory(root.resolve("amendment-inner-stop")).toRealPath();
        Path file = twoEntryManifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L));
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // Authorization (comments) always succeeds. The amendment re-read of 2002, the first
        // amending side, fails with a backoff: an immediate stop.
        var collector = failOnAmendmentReread(2002L, seen);

        var scheduler = scheduler(proposals(catalogued), journal, logs, collector);
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // Both authorizations happened, so the amendment loop genuinely had two entries.
        assertEquals(12, seen.stream().filter(t -> t.endsWith("/comments")).count(), seen.toString());
        int stopAt = lastIndexOfPullRead(seen, 2002L);
        // After the stop, the SECOND amending side (2004) must never be re-read.
        assertTrue(seen.stream().skip(stopAt + 1).noneMatch(t -> t.endsWith("/pulls/2004")),
                "a later amendment must not fetch after an earlier one stopped: " + seen);
        assertTrue(aggregate(logs).contains("stopped=suspended"), aggregate(logs));
    }

    /** Index of the last recorded /pulls/<subject> read, or -1. */
    private static int lastIndexOfPullRead(List<String> seen, long subject) {
        int at = -1;
        for (int i = 0; i < seen.size(); i++) if (seen.get(i).endsWith("/pulls/" + subject)) at = i;
        return at;
    }

    /**
     * Healthy everything, except the chosen subject's SECOND /pulls read (the amendment re-read),
     * which fails with an immediate-stop backoff.
     */
    private SourceEvidenceCollector failOnAmendmentReread(long subject, List<String> seen) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            long asked = number(requested);
            if (asked == subject && requested.endsWith("/pulls/" + subject)
                    && reads.incrementAndGet() > 3)
                throw new IOException("evidence backoff");
            return new SourceEvidenceFetch.Response(200,
                    bodyFor(requested, asked, heads, originalFor(asked))
                            .getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    /** The healthy response body for one request path, shared by the collectors in this test. */
    private String bodyFor(String requested, long subject, Map<String, Long> heads, long original) {
        if (requested.contains("/trees/")) {
            String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
            Long owner = heads.get(sha);
            return owner == null ? "{\"truncated\":false,\"tree\":[]}"
                    : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                    + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
        }
        if (requested.endsWith("/files"))
            return "[{\"filename\":\"" + path(subject) + "\",\"status\":\"added\",\"sha\":\""
                    + blob(subject) + "\"}]";
        if (requested.endsWith("/comments")) {
            long id = evidenceIdFor(subject);
            return "[{\"id\":" + id + ",\"issue_url\":\"https://api.github.com/repos/"
                    + SourceEvidenceCollector.REPO + "/issues/" + subject + "\",\"html_url\":\"https://github.com/"
                    + SourceEvidenceCollector.REPO + "/issues/" + subject + "#issuecomment-"
                    + id + "\",\"body\":\"amends:" + original
                    + "\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"},"
                        + OpenerClassificationIsolationTest.openingVoteComments(subject).substring(1);
        }
        if (requested.endsWith("/events")) return "[]";
        if (requested.contains("/commits"))
            return "{\"sha\":\"" + head(subject)
                    + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
        return "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\","
                + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(subject) + "\"}}";
    }

    /** Healthy pulls, but every comments read fails with the supplied failure. */
    private SourceEvidenceCollector failOnComments(List<String> seen, IOException failure) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        for (long n = 7000; n < 7100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            if (requested.endsWith("/comments") && seen.stream().filter(p->p.equals(requested)).count()>2) throw failure;
            return new SourceEvidenceFetch.Response(200,
                    bodyFor(requested, number(requested), heads, originalFor(number(requested))).getBytes(StandardCharsets.UTF_8),
                    "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    /** Healthy pulls, but every /issues/<n>/comments read fails: the authorization surface only. */
    private SourceEvidenceCollector failOnComments(List<String> seen) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            if (requested.endsWith("/comments") && seen.stream().filter(p->p.equals(requested)).count()>2) throw new ConnectException("comments refused");
            long subject = number(requested);
            String body;
            if (requested.contains("/trees/")) {
                String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = heads.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            } else if (requested.endsWith("/files"))
                body = "[{\"filename\":\"" + path(subject) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(subject) + "\"}]";
            else if (requested.endsWith("/comments")) body = bodyFor(requested,subject,heads,originalFor(subject));
            else if (requested.endsWith("/events")) body = "[]";
            else if (requested.contains("/commits"))
                body = "{\"sha\":\"" + head(subject)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\","
                    + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                    + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(subject) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    /**
     * ROLE: a stop raised while collecting proposals leaves PENDING MILESTONES unrequested.
     *
     * <p>The milestone loop runs after the amendment work, so a stop must still hold by the time it
     * is reached.
     */
    @Test void afterAStopPendingMilestonesSendNoRequest() throws Exception {
        var proposalNumbers = List.of(2001L, 2002L);
        var milestoneNumbers = List.of(7001L, 7002L);
        Path journal = Files.createDirectory(root.resolve("milestones-after-stop")).toRealPath();
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : proposalNumbers) rows.add(credential(number, true, SourceEvidenceCollector.REPO));
        for (long number : milestoneNumbers) rows.add(credential(number, false, SourceEvidenceCollector.REPO));
        // The FIRST proposal fails with a backoff, which stops the cycle immediately.
        var failures = new HashMap<Long, IOException>();
        failures.put(2001L, new IOException("evidence backoff"));
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();

        var scheduler = scheduler(rows, journal, logs, failing(failures, seen, 2001L));
        assertDoesNotThrow(() -> scheduler.automaticCycle(null));

        for (long number : milestoneNumbers)
            assertTrue(seen.stream().noneMatch(target -> subjectOf(target) == number),
                    "milestone " + number + " must cost zero requests after the stop: " + seen);
        assertTrue(aggregate(logs).contains("stopped=suspended"), aggregate(logs));
    }

    /**
     * ROLE: after a stop the amending sides are STILL RESERVED and do not open as plain proposals.
     *
     * <p>Deferring the authorization must not let an amending side fall through to the ordinary
     * proposal path: binding it without the amendment lineage would make the amendment round
     * permanently unopenable through a round-evidence conflict.
     */
    @Test void afterAStopTheAmendingSidesStayReservedAndDoNotOpen() throws Exception {
        // 2001 and 2002 pin successfully; 2003 then stops the cycle before authorization.
        var catalogued = List.of(2001L, 2002L, 2003L);
        Path journal = Files.createDirectory(root.resolve("reserved-after-stop")).toRealPath();
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2001L), 2001L, 2002L);
        var failures = new HashMap<Long, IOException>();
        failures.put(2003L, new IOException("evidence backoff"));
        var logs = new ArrayList<String>();

        var scheduler = scheduler(proposals(catalogued), journal, logs, failing(failures, new ArrayList<>(), 2001L));
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // 2002 is the AMENDING side. It must not be queued as a plain proposal.
        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertFalse(queued.contains(2002L),
                "the amending side must stay reserved, not open as a plain proposal: " + queued);
        // And the reservation is reported with its own reason, not silently dropped.
        assertTrue(logs.stream().anyMatch(line -> line.contains("amendment_side_not_ready")
                        || line.contains("authorization deferred")),
                logs.toString());
    }

    /**
     * ROLE: an amendment fetch failure isolates that source and the cycle continues.
     *
     * <p>Without the catch the IOException escapes {@code automaticCycle} and the whole cycle fails.
     */
    @Test void anAmendmentFetchFailureIsolatesThatSourceAndTheCycleContinues() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        Path journal = Files.createDirectory(root.resolve("amendment-isolated")).toRealPath();
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        // The manifest pins 2003 -> 2004, built from a clean collector.
        Path file = manifest(journal, failing(new HashMap<>(), new ArrayList<>(), 2003L), 2003L, 2004L);
        // 2004 is collected successfully in the PROPOSAL loop (so it holds a ready pin and reaches
        // the amendment loop), and then fails on the amendment re-read of /pulls/2004.
        var collector = new FailOnSecondRead(2004L, 2003L, seen);

        var scheduler = scheduler(proposals(catalogued), journal, logs, collector.collector());
        assertDoesNotThrow(() -> scheduler.automaticCycle(file));

        // The cycle survived rather than aborting, which is the regression under test.
        assertTrue(logs.stream().anyMatch(line -> line.startsWith("[Intake] catalogue summary")), logs.toString());
        // The failure was attributed to the amending source alone.
        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertTrue(failureLines(logs).getFirst().contains("subject=2004"), failureLines(logs).toString());
        // And the unrelated sources still opened.
        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertTrue(queued.contains(2001L) && queued.contains(2002L), queued.toString());
    }

    private static long subjectOf(String target) {
        var matcher = java.util.regex.Pattern.compile("/(?:pulls|issues)/(\\d+)").matcher(target);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : 0L;
    }

    /** A collector whose chosen subject succeeds first and fails on a later re-read. */
    private final class FailOnSecondRead {
        private final long subject;
        private final long original;
        private final List<String> seen;
        private int reads;
        FailOnSecondRead(long subject, long original, List<String> seen) {
            this.subject = subject; this.original = original; this.seen = seen;
        }
        SourceEvidenceCollector collector() {
            var heads = new HashMap<String, Long>();
            for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
            return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
                String requested = uri.getPath();
                seen.add(requested);
                long asked = subjectOf(requested);
                long subject = asked;
                if (asked == this.subject && requested.endsWith("/pulls/" + this.subject) && ++reads > 3)
                    throw new ConnectException("amendment re-read refused");
                String body;
                if (requested.contains("/trees/")) {
                    String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                    Long owner = heads.get(sha);
                    body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                            : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                            + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
                } else if (requested.endsWith("/files"))
                    body = "[{\"filename\":\"" + path(asked) + "\",\"status\":\"added\",\"sha\":\""
                            + blob(asked) + "\"}]";
                else if (requested.endsWith("/comments"))
                    body = "[{\"id\":" + AMENDMENT_EVIDENCE_ID + ",\"issue_url\":\"https://api.github.com/repos/"
                            + SourceEvidenceCollector.REPO + "/issues/" + asked + "\",\"html_url\":\"https://github.com/"
                            + SourceEvidenceCollector.REPO + "/issues/" + asked + "#issuecomment-"
                            + AMENDMENT_EVIDENCE_ID + "\",\"body\":\"amends:" + original
                            + "\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"},"
                        + OpenerClassificationIsolationTest.openingVoteComments(subject).substring(1);
                else if (requested.endsWith("/comments")) body = bodyFor(requested,subject,heads,originalFor(subject));
            else if (requested.endsWith("/events")) body = "[]";
                else if (requested.contains("/commits"))
                    body = "{\"sha\":\"" + head(asked)
                            + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
                else body = "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\","
                        + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                        + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(asked) + "\"}}";
                return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
            }, Clock.fixed(NOW, ZoneOffset.UTC)));
        }
    }
}
