// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** A bounded offline observation, never casting authority or proof from absent ledger receipts. */
public record DelegatedNoVoteVerdict(String roundId, String repository, long number, String kind,
                                     String subjectUrl, String provenanceDigest, long sourceCommentId,
                                     Instant observedAt) {
    private static final String SCHEMA = "babycdf-no-vote-verdict/v1";

    public DelegatedNoVoteVerdict {
        if (roundId == null || roundId.isBlank()) throw new IllegalArgumentException("round identity required");
        if (repository == null || repository.isBlank()) throw new IllegalArgumentException("repository required");
        if (number <= 0) throw new IllegalArgumentException("positive subject number required");
        if (kind == null || kind.isBlank()) throw new IllegalArgumentException("subject kind required");
        if (subjectUrl == null || subjectUrl.isBlank()) throw new IllegalArgumentException("subject url required");
        if (provenanceDigest == null || !provenanceDigest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("captured evidence digest required");
        if (sourceCommentId <= 0) throw new IllegalArgumentException("source comment id required");
        observedAt = Objects.requireNonNull(observedAt, "observedAt required")
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    static java.util.Optional<DelegatedNoVoteVerdict> captured(DelegatedVoteScanner.Topic topic,
            SourceEvidenceCollector.VoteCapture capture, Instant now) {
        if (!capture.complete() || capture.comments() == null || !capture.comments().isArray()
                || !capture.batch().gaps().isEmpty()) return java.util.Optional.empty();
        var subject = topic.subject();
        var entries = capture.batch().entries().stream().filter(entry -> entry.roundId().equals(topic.roundId())
                && entry.repo().equals(subject.repository()) && entry.number() == subject.number()).toList();
        if (entries.size() != 1) return java.util.Optional.empty();
        var entry = entries.getFirst();
        Object raw = entry.payload().get("result");
        if (!(raw instanceof List<?> result) || result.size() != 8 || !"open".equals(result.getFirst())
                || !(result.get(7) instanceof Number source) || source.longValue() <= 0)
            return java.util.Optional.empty();
        var created = java.util.stream.StreamSupport.stream(capture.comments().spliterator(), false)
                .filter(row -> row.path("id").asLong() == source.longValue()).toList();
        if (created.size() != 1) return java.util.Optional.empty();
        var comment = created.getFirst();
        var reactions = comment.path("reactions");
        var total = reactions.path("total_count");
        if (!reactions.isObject() || !total.isIntegralNumber() || !total.canConvertToLong()
                || total.longValue() != 0) return java.util.Optional.empty();
        var author = comment.path("user");
        if (!comment.path("body").asText().startsWith("## Vote created")
                || !author.path("login").asText().equals("git-vote[bot]")
                || !author.path("type").asText().equals("Bot") || author.path("id").asLong() != 106591916L
                || !comment.path("created_at").asText().equals(comment.path("updated_at").asText()))
            return java.util.Optional.empty();
        String url = "https://github.com/" + subject.repository()
                + (subject.kind().equals("proposal") ? "/pull/" : "/issues/") + subject.number();
        return java.util.Optional.of(new DelegatedNoVoteVerdict(topic.roundId(), subject.repository(),
                subject.number(), subject.kind(), url,
                SourceEvidence.digest(capture.comments().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                source.longValue(), now));
    }

    /** Journal marker name, bound to the round identity so one round has exactly one verdict. */
    public static String marker(String roundId) {
        return "babycdf-no-vote-v1-" + SourceEvidence.digest(roundId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + ".verdict";
    }

    byte[] payload() {
        try {
            var mapper = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            return mapper.writeValueAsBytes(List.of(SCHEMA, roundId, repository, number, kind, subjectUrl,
                    provenanceDigest, sourceCommentId, observedAt.toString()));
        } catch (Exception malformed) {
            throw new IllegalArgumentException("invalid no-vote verdict payload");
        }
    }

    public static void record(Path journal, DelegatedNoVoteVerdict verdict) throws IOException {
        Objects.requireNonNull(verdict, "verdict required");
        replace(journal, verdict.roundId(), verdict.payload());
    }

    public static void invalidate(Path journal, String roundId) throws IOException {
        replace(journal, roundId, "null".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static void replace(Path journal, String roundId, byte[] payload) throws IOException {
        Path root = IntakeLedger.validateJournal(journal);
        String temporary = marker(roundId) + "." + java.util.UUID.randomUUID();
        IntakeLedger.recordNoVoteVerdictMarker(root, temporary, payload);
        Files.move(root.resolve(temporary), root.resolve(marker(roundId)),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (var directory = java.nio.channels.FileChannel.open(root, java.nio.file.StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    /** Test-only persistence decoder; production eligibility and cadence bounds are enforced by select-manual-round.py. */
    static java.util.Optional<DelegatedNoVoteVerdict> read(Path journal, String roundId, Instant now,
                                                                  Duration maxAge) {
        if (roundId == null || roundId.isBlank() || now == null || maxAge == null || maxAge.isNegative()
                || maxAge.isZero() || maxAge.compareTo(Duration.ofHours(1)) > 0) return java.util.Optional.empty();
        try {
            Path path = IntakeLedger.validateJournal(journal).resolve(marker(roundId));
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return java.util.Optional.empty();
            var fields = new ObjectMapper().readTree(IntakeLedger.readMarker(path));
            if (!fields.isArray() || fields.size() != 9 || !SCHEMA.equals(fields.get(0).asText()))
                return java.util.Optional.empty();
            var verdict = new DelegatedNoVoteVerdict(fields.get(1).asText(), fields.get(2).asText(),
                    fields.get(3).asLong(), fields.get(4).asText(), fields.get(5).asText(),
                    fields.get(6).asText(), fields.get(7).asLong(), Instant.parse(fields.get(8).asText()));
            if (!verdict.roundId().equals(roundId)) return java.util.Optional.empty();
            if (verdict.observedAt().isAfter(now)) return java.util.Optional.empty();
            if (!verdict.observedAt().plus(maxAge).isAfter(now)) return java.util.Optional.empty();
            return java.util.Optional.of(verdict);
        } catch (IOException | RuntimeException unusable) {
            return java.util.Optional.empty();
        }
    }
}
