// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

/**
 * Completion receipt supplements, and never resets, the existing ledger cursor and journals.
 *
 * <p>Durability boundary, stated exactly: {@link #beginFull()} is the start boundary. It fsyncs the
 * journal directory after unlinking a matching receipt, so once it returns no completion receipt is
 * observable and INCREMENTAL cannot start from stale completion. It does not eliminate every crash
 * window: a crash before that unlink durably lands leaves the previous receipt in place, and the
 * next INCREMENTAL may accept a completion whose FULL run never finished. That residual window is
 * bounded by the ledger anchor, which is recomputed from the connected ledger on every use, so a
 * stale receipt still fails whenever catalogue state has moved. No separate durable run-state file
 * is introduced; the anchor check is the smaller mechanism.
 */
final class IntakeLifecycleState {
    /**
     * Authoritative ledger-side anchor.
     *
     * <p>{@link #snapshot()} is recorded once, when FULL completes: the rounds FULL opened, each as
     * {@code roundId=bindingDigest}. {@link #verify(String)} re-checks a recorded snapshot against
     * the connected ledger, requiring only that those rounds are still attested. Later growth
     * (new catalogued sources, further opened rounds, a round completing) is therefore accepted,
     * while a journal carried to ledger state that never opened those rounds is refused.
     */
    interface LedgerAnchor {
        String snapshot() throws IOException;
        void verify(String recorded) throws IOException;
    }
    private final Path receipt;
    private final Path boundary;
    private final String configuration;
    private final String boundaryConfiguration;
    private final LedgerAnchor anchor;
    IntakeLifecycleState(Path journal, String binding, LedgerAnchor anchor) throws IOException {
        Path validated = IntakeLedger.validateJournal(journal);
        this.receipt = validated.resolve("full-catalogue-v1.receipt");
        this.boundary = validated.resolve("incremental-admission-v1.boundary");
        this.configuration = "babycdf-full-v2\n" + binding + "\n";
        this.boundaryConfiguration = "babycdf-admission-v1\n" + binding + "\n";
        this.anchor = java.util.Objects.requireNonNull(anchor, "ledger anchor required");
    }

    /**
     * The durable INCREMENTAL admission boundary: the PR-number high-water mark below which a
     * source is OLD and belongs to the batches.
     *
     * <p>Deliberately a SEPARATE file rather than a fourth line in the FULL receipt. The receipt's
     * anchor token is parsed as "everything after the configuration prefix, stripped", so appending
     * to it would fold the boundary into the anchor and break verification of every existing
     * receipt. A separate file keeps the receipt byte-identical, which is also what gives old
     * journals their upgrade path for free: no file means no boundary yet.
     *
     * <p>It carries the same configuration binding as the receipt, so a boundary written for
     * another governor/package is refused rather than adopted.
     */
    boolean boundaryPresent() {
        return Files.exists(boundary, LinkOption.NOFOLLOW_LINKS);
    }

    /** The recorded boundary, or empty when none has been established in this journal yet. */
    java.util.OptionalLong recordedBoundary() throws IOException {
        if (!boundaryPresent()) return java.util.OptionalLong.empty();
        if (Files.isSymbolicLink(boundary) || !Files.isRegularFile(boundary, LinkOption.NOFOLLOW_LINKS)
                || Files.size(boundary) > 4096)
            throw new IOException("unusable INCREMENTAL admission boundary file; existing state was not reset");
        String recorded = Files.readString(boundary);
        if (!recorded.startsWith(boundaryConfiguration))
            throw new IOException("incompatible INCREMENTAL admission boundary; it was written for a different"
                    + " governor/package configuration; existing state was not reset");
        String token = recorded.substring(boundaryConfiguration.length()).strip();
        // A recorded boundary must be a POSITIVE number. 0 is rejected on READ, not merely on
        // write, because a hand-written or corrupted 0 is the single most dangerous value this file
        // can hold: "number > 0" admits every catalogued source, so one edited byte would turn
        // admit=new into a full catalogue recollection. No legitimate value can be 0 either, which
        // is what makes rejecting it free: GitHub numbers are >= 1, and an EMPTY catalogue records
        // no file at all rather than recording 0 (see Intake.establishAdmissionBoundary). So 0 can
        // only ever mean tampering or corruption, and it gets the same fail-closed treatment.
        if (!token.matches("[1-9][0-9]{0,18}"))
            throw new IOException("invalid INCREMENTAL admission boundary; it must be a positive number,"
                    + " and a recorded zero would admit the entire catalogue; existing state was not reset");
        return java.util.OptionalLong.of(Long.parseLong(token));
    }

    /**
     * Establishes the boundary ONCE, at the first INCREMENTAL start under {@code admit=new}.
     *
     * <p>Returns the boundary actually in force. An already-recorded boundary is returned unchanged
     * and is never moved, in EITHER direction: forwards would silently abandon proposals that were
     * new a moment ago, and backwards would re-admit the old catalogue this mode exists to skip.
     * That makes repeated starts idempotent and a restart a no-op.
     */
    long establishBoundary(long candidate) throws IOException {
        // Symmetric with recordedBoundary: only a positive boundary may ever be written, so the
        // file can never come to hold the catalogue-wide-admission value 0.
        if (candidate < 1) throw new IOException("INCREMENTAL admission boundary must be a positive number");
        var recorded = recordedBoundary();
        if (recorded.isPresent()) return recorded.getAsLong();
        writeTo(boundary, boundaryConfiguration + candidate + "\n");
        return candidate;
    }
    private String binding() throws IOException {
        String digest = anchor.snapshot();
        if (digest == null || digest.isBlank() || digest.chars().anyMatch(Character::isWhitespace))
            throw new IOException("ledger anchor must be a single nonblank token");
        return configuration + digest + "\n";
    }
    /** The anchor token recorded in an existing receipt, without the configuration prefix. */
    private String recordedAnchor(String receiptContents) {
        return receiptContents.substring(configuration.length()).strip();
    }
    /**
     * Whether a FULL checkpoint FILE is present, without judging it.
     *
     * <p>Presence only: a present receipt is still fully validated by {@link #requireCompleted()},
     * including its configuration binding and its ledger anchor. This exists so INCREMENTAL can
     * distinguish "no FULL has ever run in this journal", which is a legitimate cold start after
     * batch runs, from "a FULL checkpoint exists", which keeps the unchanged strict path. It must
     * never be used as a substitute for verification.
     */
    boolean checkpointPresent() {
        return Files.exists(receipt, LinkOption.NOFOLLOW_LINKS);
    }
    /**
     * Monotone anchor upgrade: re-records the receipt over a SUPERSET of the rounds it already
     * records, once the recorded anchor has verified.
     *
     * <p>The anchor was write-once per FULL run, which is why a round adopted from another
     * container after the checkpoint could never be added to it. Upgrading is sound only in one
     * direction: the new token must still contain every round the old one recorded, so an upgrade
     * can only ever ADD facts that the connected ledger currently attests. A token that would drop
     * a recorded round is refused, so this can never launder a reset, cloned or tampered journal
     * into a passing checkpoint.
     *
     * <p>Returns true when the receipt was actually rewritten.
     */
    boolean upgradeAnchor() throws IOException {
        if (!checkpointPresent()) return false;
        // O7: the full requireCompleted() is NOT repeated here. The production caller
        // (Intake.incrementalStart) runs it immediately before this call, so repeating it meant a
        // second round of ledger attestation reads for no added safety. What is kept is the cheap,
        // ledger-free part, because this method stays callable directly and must not be weaker on
        // its own: readable() rejects a symlinked, irregular or oversized receipt and, critically,
        // a receipt whose configuration binding is foreign. Without that check a foreign receipt
        // could be re-recorded under OUR binding, which would launder it.
        //
        // The attestation half is not lost, it is implied: `current` below comes from
        // anchor.snapshot(), which re-attests every round it reports, so a recorded set that is a
        // SUBSET of `current` is necessarily still attested. The monotone test therefore carries the
        // same guarantee requireCompleted's verify() gave, derived from fresher evidence.
        String recorded = recordedAnchor(readable());
        String current = anchor.snapshot();
        if (current.equals(recorded)) return false;
        if (!monotone(recorded, current))
            throw new IOException("refusing a non-monotone FULL checkpoint anchor upgrade: the connected ledger"
                    + " no longer attests every round the checkpoint recorded; existing state was not reset");
        write(configuration + current + "\n");
        return true;
    }
    /** True when every round the recorded token names is still named by the candidate token. */
    private static boolean monotone(String recorded, String candidate) {
        var kept = new java.util.HashSet<String>();
        for (String entry : body(candidate).split(",", -1)) kept.add(entry);
        if (body(recorded).equals("none")) return true;
        for (String entry : body(recorded).split(",", -1)) if (!kept.contains(entry)) return false;
        return true;
    }
    private static String body(String token) {
        int marker = token.indexOf(':');
        return marker < 0 ? token : token.substring(marker + 1);
    }
    /**
     * The receipt's contents after the file-shape and configuration-binding checks, with no ledger
     * access at all. Shared by {@link #requireCompleted()} and {@link #upgradeAnchor()} so neither
     * can drift from the other on what counts as a usable, own-binding receipt.
     */
    private String readable() throws IOException {
        if (!Files.exists(receipt, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("INCREMENTAL requires a completed FULL checkpoint; run INTAKE_LIFECYCLE=full with this journal first");
        if (Files.isSymbolicLink(receipt) || !Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                || Files.size(receipt) > 65536)
            throw new IOException("unusable FULL checkpoint file; existing state was not reset");
        String recorded = Files.readString(receipt);
        if (!recorded.startsWith(configuration))
            throw new IOException("incompatible FULL checkpoint; restore the matching governor/package journal or run FULL in a separate journal; existing state was not reset");
        return recorded;
    }
    void requireCompleted() throws IOException {
        String recorded = readable();
        // Re-verified against the connected ledger: the rounds recorded at FULL time must still be
        // attested. Growth since FULL is accepted; a restored, cloned or reset stack that never
        // opened those rounds is refused.
        anchor.verify(recordedAnchor(recorded));
    }
    void beginFull() throws IOException {
        if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS)) {
            requireCompleted();
            Files.delete(receipt);
            try (var directory = FileChannel.open(receipt.getParent(), StandardOpenOption.READ)) { directory.force(true); }
        }
    }
    void complete() throws IOException {
        if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS)) { requireCompleted(); return; }
        write(binding());
    }
    /**
     * Records the checkpoint for an INCREMENTAL cold start, when no FULL has ever run here.
     *
     * <p>This is the batch-era bootstrap: batches already opened the rounds, so the catalogue state
     * INCREMENTAL must protect is whatever the connected ledger attests right now. The anchor is
     * taken through the same {@code snapshot()} path FULL uses, so the same attestation and bound
     * governor checks apply, and the receipt is byte-identical in shape to a FULL one. It refuses
     * to overwrite an existing checkpoint.
     */
    void bootstrapFromLedger() throws IOException {
        if (Files.exists(receipt, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("a FULL checkpoint already exists; bootstrap must not overwrite it");
        write(binding());
    }
    private void write(String contents) throws IOException {
        writeTo(receipt, contents);
    }
    /** The same atomic, fsynced write the receipt uses, so the boundary is equally durable. */
    private void writeTo(Path target, String contents) throws IOException {
        Path next = Files.createTempFile(target.getParent(), "full-catalogue-", ".pending");
        try (var output = FileChannel.open(next, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(contents);
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
        Files.move(next, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = FileChannel.open(target.getParent(), StandardOpenOption.READ)) { directory.force(true); }
    }
}
