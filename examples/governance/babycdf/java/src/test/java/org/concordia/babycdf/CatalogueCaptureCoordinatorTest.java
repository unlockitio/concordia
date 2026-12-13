// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueCaptureCoordinatorTest {
    @TempDir Path root;
    @Test void pendingCaptureGetsCompletedCycleBeforeNextWriter() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var writer = coordinator.writer();
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var capture = new Thread(() -> {
            try (var lease = coordinator.capture()) {
                captured.countDown();
                release.await();
            } catch (Throwable problem) { failure.set(problem); }
        });
        capture.start();
        try {
            assertFalse(captured.await(100, TimeUnit.MILLISECONDS));
            writer.close();
            assertTrue(captured.await(5, TimeUnit.SECONDS));
            var nextEntered = new CountDownLatch(1);
            var next = new Thread(() -> {
                try (var lease = coordinator.writer()) { nextEntered.countDown(); }
                catch (Throwable problem) { failure.set(problem); }
            });
            next.start();
            assertFalse(nextEntered.await(100, TimeUnit.MILLISECONDS));
            release.countDown();
            next.join(5000);
            assertFalse(next.isAlive());
            assertEquals(0, nextEntered.getCount());
        } finally {
            release.countDown();
            capture.interrupt();
            capture.join(5000);
            writer.close();
        }
        assertNull(failure.get());
    }
    @Test void continuousWriterYieldsToPendingCapture() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var firstCycle = new CountDownLatch(1);
        var finishCycle = new CountDownLatch(1);
        var captured = new CountDownLatch(1);
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var writer = new Thread(() -> {
            try {
                try (var cycle = coordinator.writer()) {
                    firstCycle.countDown();
                    finishCycle.await();
                }
                while (!stop.get()) try (var cycle = coordinator.writer()) { Thread.yield(); }
            } catch (InterruptedException expected) { }
            catch (Throwable problem) { failure.set(problem); }
        });
        writer.start();
        assertTrue(firstCycle.await(5, TimeUnit.SECONDS));
        var requested = new CountDownLatch(1);
        var captureCoordinator = new CatalogueCaptureCoordinator(root, TimeUnit.SECONDS.toNanos(5),
                System::nanoTime, millis -> { requested.countDown(); Thread.sleep(millis); });
        var capture = new Thread(() -> {
            try (var lease = captureCoordinator.capture()) { captured.countDown(); }
            catch (Throwable problem) { failure.set(problem); }
        });
        capture.start();
        try {
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            finishCycle.countDown();
            assertTrue(captured.await(5, TimeUnit.SECONDS));
        } finally {
            stop.set(true);
            finishCycle.countDown();
            writer.interrupt();
            capture.interrupt();
            writer.join(5000);
            capture.join(5000);
        }
        assertNull(failure.get());
    }
    @Test void timedOutCaptureReleasesRequestAndAdmission() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var coordinator = new CatalogueCaptureCoordinator(root, 1000000, clock::get,
                millis -> clock.addAndGet(millis * 1000000));
        try (var writer = coordinator.writer()) {
            assertThrows(CatalogueCaptureWait.class, coordinator::capture);
        }
        try (var writer = coordinator.writer()) { assertNotNull(writer); }
    }
    @Test void captureExcludesSecondCaptureAndWriter() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var entered = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        Thread contender;
        try (var capture = coordinator.capture()) {
            contender = new Thread(() -> {
                try (var second = coordinator.capture()) { entered.countDown(); }
                catch (Throwable problem) { failure.set(problem); }
            });
            contender.start();
            assertFalse(entered.await(100, TimeUnit.MILLISECONDS));
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        contender.join(5000);
        assertNull(failure.get());
        try (var writer = coordinator.writer()) { assertFalse(contender.isAlive()); }
    }
    @Test void realProcessWriterExcludesCaptureAndTerminationReleasesLock() throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                LockProcess.class.getName(), root.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));
            assertEquals("locked", reader.readLine());
            var captured = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            var capture = new Thread(() -> {
                try (var lease = new CatalogueCaptureCoordinator(root).capture()) { captured.countDown(); }
                catch (Throwable problem) { failure.set(problem); }
            });
            capture.start();
            assertFalse(captured.await(100, TimeUnit.MILLISECONDS));
            process.destroy();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            assertTrue(captured.await(5, TimeUnit.SECONDS));
            capture.join(5000);
            assertNull(failure.get());
        } finally {
            process.destroyForcibly();
            process.waitFor();
        }
    }
    public static final class LockProcess {
        public static void main(String[] args) throws Exception {
            try (var lease = new CatalogueCaptureCoordinator(Path.of(args[0])).writer()) {
                System.out.println("locked");
                System.out.flush();
                Thread.sleep(30000);
            }
        }
    }
    @Test void interruptedPendingCaptureReleasesAdmission() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var failure = new AtomicReference<Throwable>();
        Thread capture;
        try (var writer = coordinator.writer()) {
            capture = new Thread(() -> {
                try (var lease = coordinator.capture()) { failure.set(new AssertionError("captured active writer")); }
                catch (InterruptedException expected) { }
                catch (Throwable problem) { failure.set(problem); }
            });
            capture.start();
            capture.interrupt();
            capture.join(5000);
            assertFalse(capture.isAlive());
        }
        try (var writer = coordinator.writer()) { assertNull(failure.get()); }
    }
}
