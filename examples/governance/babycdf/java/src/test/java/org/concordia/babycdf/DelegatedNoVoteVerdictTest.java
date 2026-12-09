package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DelegatedNoVoteVerdictTest {
    @TempDir Path journal;
    final Instant now = Instant.parse("2026-12-02T12:00:00Z");

    DelegatedNoVoteVerdict verdict(String digest, Instant at) {
        return new DelegatedNoVoteVerdict("repository/issues/817/9001", "repository", 817,
                "milestone", "https://github.com/repository/issues/817", digest, 9001, at);
    }

    @Test void timestampWritesMilliseconds() {
        var value = verdict("a".repeat(64), Instant.parse("2026-12-02T12:00:00.123456789Z"));
        assertEquals(Instant.parse("2026-12-02T12:00:00.123Z"), value.observedAt());
        assertTrue(new String(value.payload(), java.nio.charset.StandardCharsets.UTF_8).contains("2026-12-02T12:00:00.123Z"));
    }

    @Test void missingStaleFutureAndMalformedAreIneligible() throws Exception {
        var first = verdict("a".repeat(64), now);
        assertTrue(DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now, Duration.ofSeconds(30)).isEmpty());
        DelegatedNoVoteVerdict.record(journal.toRealPath(), first);
        assertEquals(first, DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now, Duration.ofSeconds(30)).orElseThrow());
        assertTrue(DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now.plusSeconds(31), Duration.ofSeconds(30)).isEmpty());
        assertTrue(DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now.minusSeconds(1), Duration.ofSeconds(30)).isEmpty());
        Files.writeString(journal.resolve(DelegatedNoVoteVerdict.marker(first.roundId())), "malformed");
        assertTrue(DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now, Duration.ofSeconds(30)).isEmpty());
    }

    @Test void onlyCompleteCorrelatedPendingCaptureProducesVerdict() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var comments = json.readTree("[{\"id\":9001,\"body\":\"## Vote created\",\"created_at\":\"2026-12-02T12:00:00Z\",\"updated_at\":\"2026-12-02T12:00:00Z\",\"reactions\":{\"total_count\":0},\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}]");
        var subject = new AttributedVoteInputs.Subject("repository", 817, "milestone", "");
        var topic = new DelegatedVoteScanner.Topic("proposal", "repository/issues/817/9001", "authorization", subject);
        var entry = new SourceEvidence.Entry(now, "command", "repository", 817, 9001, topic.roundId(), "",
                java.util.Map.of("result", java.util.List.of("open", 0, 0, 0, 0, "", now.toString(), 9001)));
        var batch = new SourceEvidenceCollector.Batch(java.util.List.of(entry), java.util.List.of(), now, now);
        var capture = new SourceEvidenceCollector.VoteCapture(batch, comments, true);
        assertEquals(9001, DelegatedNoVoteVerdict.captured(topic, capture, now).orElseThrow().sourceCommentId());
        var creation = (com.fasterxml.jackson.databind.node.ObjectNode) comments.get(0);
        creation.remove("reactions");
        assertTrue(DelegatedNoVoteVerdict.captured(topic, capture, now).isEmpty());
        for (String reaction : java.util.List.of("+1", "-1", "eyes")) {
            creation.set("reactions", json.readTree("{\"total_count\":1,\"" + reaction + "\":1}"));
            assertTrue(DelegatedNoVoteVerdict.captured(topic, capture, now).isEmpty(), reaction);
        }
        creation.set("reactions", json.readTree("{\"total_count\":\"0\"}"));
        assertTrue(DelegatedNoVoteVerdict.captured(topic, capture, now).isEmpty());
        creation.set("reactions", json.readTree("{\"total_count\":0}"));
        assertTrue(DelegatedNoVoteVerdict.captured(topic, new SourceEvidenceCollector.VoteCapture(batch, comments, false), now).isEmpty());
        var changed = new SourceEvidence.Entry(now, "command", "repository", 817, 9001, topic.roundId(), "",
                java.util.Map.of("result", java.util.List.of("passed", 3, 0, 0, 4, "100", now.toString(), 9002)));
        var voted = new SourceEvidenceCollector.Batch(java.util.List.of(changed), java.util.List.of(), now, now);
        assertTrue(DelegatedNoVoteVerdict.captured(topic, new SourceEvidenceCollector.VoteCapture(voted, comments, true), now).isEmpty());
    }

    @Test void newerObservationSupersedesAndInvalidationRemovesEligibility() throws Exception {
        var first = verdict("a".repeat(64), now);
        var second = verdict("b".repeat(64), now.plusSeconds(1));
        DelegatedNoVoteVerdict.record(journal.toRealPath(), first);
        DelegatedNoVoteVerdict.record(journal.toRealPath(), second);
        assertEquals(second, DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now.plusSeconds(1), Duration.ofSeconds(30)).orElseThrow());
        DelegatedNoVoteVerdict.invalidate(journal.toRealPath(), first.roundId());
        assertTrue(DelegatedNoVoteVerdict.read(journal.toRealPath(), first.roundId(), now.plusSeconds(1), Duration.ofSeconds(30)).isEmpty());
    }
}
