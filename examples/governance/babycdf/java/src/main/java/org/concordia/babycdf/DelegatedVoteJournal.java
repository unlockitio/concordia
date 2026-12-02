// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Minimal durable intent record for delegated casts, reusing the existing exclusive journal
 * primitive. An intent is persisted before the submission RPC, so a restart can never conclude
 * from an absent active contract that no submission was in flight.
 *
 * <p>This journal records intent only. It is never evidence that a cast succeeded: the ledger
 * receipt is the only success evidence, and a journal write failure after an actual successful
 * cast must not cause a duplicate on restart.
 */
public class DelegatedVoteJournal {
    @FunctionalInterface public interface Persist { void write(Path journal, String name, byte[] payload) throws IOException; }
    private final Path root;
    private final Persist persist;

    public DelegatedVoteJournal(Path root) { this(root, DelegatedVoteJournal::defaultPersist); }

    DelegatedVoteJournal(Path root, Persist persist) {
        this.root = IntakeLedger.validateJournal(root);
        this.persist = Objects.requireNonNull(persist);
    }

    private static void defaultPersist(Path journal, String name, byte[] payload) throws IOException {
        IntakeLedger.recordDelegatedVoteMarker(journal, name, payload);
    }

    /**
     * Records the exact command bytes before transmission. An already-present intent for the same
     * command is the restart case: the payload must be identical, and the caller must reconcile
     * against ledger state rather than resubmit blindly.
     */
    public Outcome recordIntent(String commandId, byte[] payload) throws IOException {
        String name = DelegatedVoteCommand.intentMarker(commandId);
        Path existing = root.resolve(name);
        if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(IntakeLedger.readMarker(existing), payload))
                throw new IOException("delegated vote intent payload changed for the same command identity");
            return Outcome.EXISTING;
        }
        // Exclusive CREATE_NEW is the race arbiter: if a concurrent writer won, only that writer
        // may transmit. Losing the race is EXISTING, never a second authorized send.
        try { persist.write(root, name, payload); }
        catch (java.nio.file.FileAlreadyExistsException raced) {
            if (!java.util.Arrays.equals(IntakeLedger.readMarker(existing), payload))
                throw new IOException("concurrent delegated vote intent with a different payload", raced);
            return Outcome.EXISTING;
        }
        return Outcome.RECORDED;
    }

    public boolean hasIntent(String commandId) {
        return Files.exists(root.resolve(DelegatedVoteCommand.intentMarker(commandId)), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Records an observed durable receipt. Failure here cannot retract an actual ledger cast, so
     * the caller treats a receipt-write failure as a reported inconsistency, never as a reason to
     * cast again.
     */
    public void recordReceipt(String commandId, String ballotCid) throws IOException {
        String name = DelegatedVoteCommand.receiptMarker(commandId);
        byte[] payload = ballotCid.getBytes(StandardCharsets.US_ASCII);
        Path existing = root.resolve(name);
        if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(IntakeLedger.readMarker(existing), payload))
                throw new IOException("delegated vote receipt conflict; no overwrite");
            return;
        }
        persist.write(root, name, payload);
    }

    public boolean hasReceipt(String commandId) {
        return Files.exists(root.resolve(DelegatedVoteCommand.receiptMarker(commandId)), LinkOption.NOFOLLOW_LINKS);
    }

    public enum Outcome { RECORDED, EXISTING }
}
