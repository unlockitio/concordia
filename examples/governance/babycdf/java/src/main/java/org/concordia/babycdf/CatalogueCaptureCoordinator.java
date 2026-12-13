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

/** A pending capture closes admission to the next sweep, not to the writer lifetime. */
final class CatalogueCaptureCoordinator {
    private static final java.util.Set<Path> LOCAL_LOCKS = new java.util.HashSet<>();
    private final Path directory;
    private final long timeoutNanos;
    private final java.util.function.LongSupplier clock;
    private final CatalogueCohortCli.Wait wait;
    CatalogueCaptureCoordinator(Path directory) throws IOException {
        this(directory, java.util.concurrent.TimeUnit.SECONDS.toNanos(60), System::nanoTime, Thread::sleep);
    }
    CatalogueCaptureCoordinator(Path directory, long timeoutNanos,
            java.util.function.LongSupplier clock, CatalogueCohortCli.Wait wait) throws IOException {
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
            try (var admission = acquire("capture-admission.lock", started);
                 var request = tryAcquire("capture-request.lock")) {
                if (bootstrap || request != null) return acquire("catalogue-cycle.lock", started);
            }
            if (clock.getAsLong() - started >= timeoutNanos)
                throw new CatalogueCaptureWait();
            wait.sleep(10);
        }
    }
    Lease request(CatalogueCaptureDeadline deadline) throws IOException, InterruptedException {
        return acquire("capture-request.lock", deadline);
    }
    Lease captureCycle(CatalogueCaptureDeadline deadline) throws IOException, InterruptedException {
        var admission = acquire("capture-admission.lock", deadline);
        try { return new Lease(admission, acquire("catalogue-cycle.lock", deadline)); }
        catch (IOException | InterruptedException | RuntimeException failure) {
            admission.close();
            throw failure;
        }
    }
    private Lease acquire(String name, CatalogueCaptureDeadline deadline) throws IOException, InterruptedException {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            deadline.check();
            var lease = tryAcquire(name);
            if (lease != null) return lease;
            wait.sleep(Math.min(10, Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline.remaining()))));
        }
    }
    Lease capture() throws IOException, InterruptedException {
        long started = clock.getAsLong();
        var request = acquire("capture-request.lock", started);
        try {
            var admission = acquire("capture-admission.lock", started);
            try {
                return new Lease(request, new Lease(admission, acquire("catalogue-cycle.lock", started)));
            } catch (IOException | InterruptedException | RuntimeException failure) {
                admission.close();
                throw failure;
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            request.close();
            throw failure;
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
