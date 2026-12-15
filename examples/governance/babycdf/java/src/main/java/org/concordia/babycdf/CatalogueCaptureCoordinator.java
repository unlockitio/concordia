// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Cross-process catalogue writer coordination, independent of source opening. */
final class CatalogueCaptureCoordinator {
    private static final java.util.Set<Path> LOCAL_LOCKS = new java.util.HashSet<>();
    private final Path directory;
    private final long timeoutNanos;
    private final java.util.function.LongSupplier clock;
    @FunctionalInterface interface Wait { void sleep(long millis) throws InterruptedException; }
    private final Wait wait;
    CatalogueCaptureCoordinator(Path directory) throws IOException {
        this(directory, java.util.concurrent.TimeUnit.SECONDS.toNanos(60), System::nanoTime, Thread::sleep);
    }
    CatalogueCaptureCoordinator(Path directory, long timeoutNanos,
            java.util.function.LongSupplier clock, Wait wait) throws IOException {
        this.directory = IntakeLedger.validateJournal(directory);
        this.timeoutNanos = timeoutNanos;
        this.clock = clock;
        this.wait = wait;
    }
    static CatalogueCaptureCoordinator forJournal(Path journal) throws IOException {
        String shared = System.getenv("BABYCDF_CATALOGUE_COORDINATION");
        return new CatalogueCaptureCoordinator(shared == null || shared.isBlank() ? journal : Path.of(shared));
    }
    Lease writer() throws IOException, InterruptedException { return writer(false); }
    Lease writer(boolean bootstrap) throws IOException, InterruptedException {
        long started = clock.getAsLong();
        while (true) {
            return acquire("catalogue-cycle.lock", started);
        }
    }
    private Lease tryAcquire(String name) throws IOException {
        Path path = directory.resolve(name);
        synchronized (LOCAL_LOCKS) {
            if (LOCAL_LOCKS.contains(path)) return null;
            if (Files.isSymbolicLink(path)) throw new IOException("coordination lock must not be a symlink");
            var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            try {
                FileLock lock;
                try { lock = channel.tryLock(); }
                catch (OverlappingFileLockException busy) { lock = null; }
                if (lock != null) {
                    LOCAL_LOCKS.add(path);
                    return new Lease(() -> {
                        synchronized (LOCAL_LOCKS) {
                            try { channel.close(); }
                            finally { LOCAL_LOCKS.remove(path); }
                        }
                    }, lock);
                }
                channel.close();
                return null;
            } catch (IOException | RuntimeException failure) {
                channel.close();
                throw failure;
            }
        }
    }
    private Lease acquire(String name, long started) throws IOException, InterruptedException {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (clock.getAsLong() - started >= timeoutNanos)
                throw new CatalogueCaptureWait();
            var lease = tryAcquire(name);
            if (lease != null) return lease;
            wait.sleep(10);
        }
    }
    static final class Lease implements AutoCloseable {
        private final AutoCloseable first;
        private final AutoCloseable second;
        private boolean closed;
        Lease(AutoCloseable first, AutoCloseable second) { this.first = first; this.second = second; }
        public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                try { second.close(); }
                finally { first.close(); }
            } catch (IOException failure) { throw failure; }
            catch (Exception failure) { throw new IOException("coordination lock release failed", failure); }
        }
    }
}
