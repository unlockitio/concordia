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
    @Test void writersSerializeAndReleaseOwnership() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var entered = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var first = coordinator.writer();
        var second = new Thread(() -> {
            try (var lease = coordinator.writer()) { entered.countDown(); }
            catch (Throwable problem) { failure.set(problem); }
        });
        second.start();
        try {
            assertFalse(entered.await(100, TimeUnit.MILLISECONDS));
            first.close();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            second.join(5000);
            assertNull(failure.get());
        } finally { first.close(); second.interrupt(); second.join(5000); }
    }
    @Test void timedOutWriterDoesNotPreventLaterWriter() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var coordinator = new CatalogueCaptureCoordinator(root, 1000000, clock::get,
                millis -> clock.addAndGet(millis * 1000000));
        try (var first = coordinator.writer()) {
            assertThrows(CatalogueCaptureWait.class, coordinator::writer);
        }
        try (var next = coordinator.writer()) { assertNotNull(next); }
    }
    @Test void interruptedWriterDoesNotLeakOwnership() throws Exception {
        var coordinator = new CatalogueCaptureCoordinator(root);
        var failure = new AtomicReference<Throwable>();
        try (var first = coordinator.writer()) {
            var second = new Thread(() -> {
                try (var lease = coordinator.writer()) { failure.set(new AssertionError("unexpected ownership")); }
                catch (InterruptedException expected) { }
                catch (Throwable problem) { failure.set(problem); }
            });
            second.start(); second.interrupt(); second.join(5000);
            assertFalse(second.isAlive());
        }
        try (var next = coordinator.writer()) { assertNull(failure.get()); }
    }
}
