// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.*;

final class ConsumerOwner implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;
    private final Thread shutdown;
    ConsumerOwner(Path journal, WorkerRole role) throws IOException {
        Path path = IntakeLedger.validateJournal(journal).resolve(role.command() + "-rounds.lock");
        if (Files.isSymbolicLink(path)) throw new IOException("consumer lock must not be a symlink");
        channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            lock = channel.tryLock();
            if (lock == null) throw new IOException("consumer role already running");
        } catch (IOException | OverlappingFileLockException failure) {
            channel.close();
            throw new IOException("consumer role already owned", failure);
        }
        var worker = Thread.currentThread();
        shutdown = new Thread(() -> {
            worker.interrupt();
            try { worker.join(8000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }, role.command() + "-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
    }
    @Override public void close() throws IOException {
        try { Runtime.getRuntime().removeShutdownHook(shutdown); }
        catch (IllegalStateException shuttingDown) { }
        try { lock.release(); } finally { channel.close(); }
    }
}
