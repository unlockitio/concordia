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
    private final String configuration;
    private final LedgerAnchor anchor;
    IntakeLifecycleState(Path journal, String binding, LedgerAnchor anchor) throws IOException {
        this.receipt = IntakeLedger.validateJournal(journal).resolve("full-catalogue-v1.receipt");
        this.configuration = "babycdf-full-v2\n" + binding + "\n";
        this.anchor = java.util.Objects.requireNonNull(anchor, "ledger anchor required");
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
    void requireCompleted() throws IOException {
        if (!Files.exists(receipt, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("INCREMENTAL requires a completed FULL checkpoint; run INTAKE_LIFECYCLE=full with this journal first");
        if (Files.isSymbolicLink(receipt) || !Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                || Files.size(receipt) > 65536)
            throw new IOException("unusable FULL checkpoint file; existing state was not reset");
        String recorded = Files.readString(receipt);
        if (!recorded.startsWith(configuration))
            throw new IOException("incompatible FULL checkpoint; restore the matching governor/package journal or run FULL in a separate journal; existing state was not reset");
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
        String binding = binding();
        Path next = Files.createTempFile(receipt.getParent(), "full-catalogue-", ".pending");
        try (var output = FileChannel.open(next, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(binding);
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
        Files.move(next, receipt, StandardCopyOption.ATOMIC_MOVE);
        try (var directory = FileChannel.open(receipt.getParent(), StandardOpenOption.READ)) { directory.force(true); }
    }
}
