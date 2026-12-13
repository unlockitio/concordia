// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueCohortCliTest {
    @TempDir Path root;
    String[] arguments(String operation) throws Exception {
        Path journal = root.resolve("journal");
        if (!Files.exists(journal)) Files.createDirectory(journal);
        return new String[]{operation, "6865", "owner", "a".repeat(64), "b".repeat(64),
            "governor", "user", journal.toString(), root.resolve("batch.manifest").toString(),
            "proposals", "0", "1", "ALL"};
    }
    CatalogueGenerationView.Cohort cohort() {
        return new CatalogueGenerationView.Cohort(
            new CatalogueGenerationView.Checkpoint("checkpoint", 7, "c".repeat(64), false, true),
            List.of(new CatalogueGenerationView.Source(1, "original-cid", "d".repeat(64))));
    }
    @Test void legacyBundledMainRefusesBeforeConnecting() {
        var failure = assertThrows(IllegalArgumentException.class,
            () -> Intake.main(new String[]{"--integrated-demo"}));
        assertTrue(failure.getMessage().contains("--worker-role cataloguer"));
    }
    @Test void productionEntryReusesLocalManifestBeforeCoordination() throws Exception {
        CatalogueCohortCli.run(arguments("capture"), config -> Optional.of(cohort()), line -> {});
        var logs = new ArrayList<String>();
        CatalogueCohortCli.CoordinationFactory forbidden = journal -> {
            fail("local production entry must not create coordination or connect");
            return null;
        };
        CatalogueCohortCli.captureMain(arguments("status"), forbidden, logs::add);
        CatalogueCohortCli.captureMain(arguments("capture"), forbidden, logs::add);
        assertEquals(2, logs.size());
        var mismatch = arguments("status");
        mismatch[5] = "another-governor";
        assertThrows(IOException.class, () -> CatalogueCohortCli.captureMain(mismatch, forbidden, logs::add));
    }
    @Test void productionProcessLocalCommandsIgnoreUnavailableCoordination() throws Exception {
        CatalogueCohortCli.run(arguments("capture"), config -> Optional.of(cohort()), line -> {});
        for (String operation : List.of("status", "capture")) {
            var command = new ArrayList<String>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.add("-cp");
            command.add(System.getProperty("java.class.path"));
            command.add(CatalogueCohortCli.class.getName());
            command.addAll(List.of(arguments(operation)));
            var builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().put("BABYCDF_CATALOGUE_COORDINATION", root.resolve("absent").toString());
            var process = builder.start();
            assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
            var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            assertTrue(output.contains("generation=7"), output);
            assertFalse(Files.exists(root.resolve("absent")));
        }
    }
    @Test void productionMissingStatusNeverCreatesCoordination() throws Exception {
        assertThrows(IOException.class, () -> CatalogueCohortCli.captureMain(arguments("status"),
                journal -> { fail("missing status must remain local"); return null; }, line -> {}));
    }
    @Test void capturesOnceAndStatusNeverConnects() throws Exception {
        var logs = new ArrayList<String>();
        CatalogueCohortCli.run(arguments("capture"), config -> Optional.of(cohort()), logs::add);
        byte[] before = Files.readAllBytes(root.resolve("batch.manifest"));
        CatalogueCohortCli.run(arguments("capture"), config -> fail("must reuse captured generation"), logs::add);
        CatalogueCohortCli.run(arguments("status"), config -> fail("status must be local"), logs::add);
        assertArrayEquals(before, Files.readAllBytes(root.resolve("batch.manifest")));
        assertEquals(3, logs.size());
        assertTrue(logs.stream().allMatch(line -> line.contains("generation=7") && line.contains("selected=1")));
    }
    @Test void batchItemsDeriveFromOneFrozenGenerationWithoutRecapture() throws Exception {
        var first = Arrays.copyOf(arguments("capture"),14);
        first[13] = root.resolve("generation").toString();
        CatalogueCohortCli.run(first, config -> Optional.of(cohort()), line -> {});
        var second = first.clone();
        second[8] = root.resolve("second.manifest").toString();
        second[10] = "1";
        CatalogueCohortCli.run(second, config -> fail("batch must not recapture latest generation"), line -> {});
        var manifest = CatalogueCohortManifest.read(Path.of(second[8]),CatalogueCohortCli.parse(second).context());
        assertEquals(cohort(),manifest.cohort());
    }
    @Test void incompleteGenerationWaitsWithoutPublishing() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var failure = assertThrows(CatalogueCaptureWait.class, () -> CatalogueCohortCli.run(arguments("capture"),
            config -> { attempts.incrementAndGet(); return Optional.empty(); },
            line -> fail("no completed manifest"), 2000000, clock::get,
            millis -> clock.addAndGet(millis * 1000000)));
        assertTrue(failure.getMessage().startsWith("WAIT:"));
        assertEquals(1, attempts.get());
        assertFalse(Files.exists(root.resolve("batch.manifest")));
    }
    @Test void typedWaitThenSuccessPublishesOnce() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        CatalogueCohortCli.run(arguments("capture"), config -> {
            if (attempts.incrementAndGet() == 1) throw new CatalogueCaptureWait();
            return Optional.of(cohort());
        }, line -> {}, 200000000, clock::get, millis -> clock.addAndGet(millis * 1000000));
        assertEquals(2, attempts.get());
        assertEquals(cohort(), CatalogueCohortManifest.read(root.resolve("batch.manifest"),
                CatalogueCohortCli.parse(arguments("capture")).context()).cohort());
    }
    @Test void interruptedRetryNeverPublishesSeedOrManifest() throws Exception {
        var args = Arrays.copyOf(arguments("capture"), 14);
        args[13] = root.resolve("generation").toString();
        assertThrows(InterruptedException.class, () -> CatalogueCohortCli.run(args,
                config -> Optional.empty(), line -> fail("no manifest"), 200000000,
                () -> 0, millis -> { throw new InterruptedException(); }));
        assertFalse(Files.exists(root.resolve("generation")));
        assertFalse(Files.exists(root.resolve("batch.manifest")));
    }
    @Test void captureBeforeBootstrapReleasesCycleThenHoldsCompletedPublication() throws Exception {
        var coordination = new CatalogueCaptureCoordinator(root);
        var deadline = new CatalogueCaptureDeadline(5000000000L, System::nanoTime);
        var complete = new java.util.concurrent.atomic.AtomicBoolean();
        var committed = new java.util.concurrent.CountDownLatch(1);
        try (var request = coordination.request(deadline);
             var capture = new CatalogueCohortCli.CoordinatedCapture(coordination, deadline,
                     config -> complete.get() ? Optional.of(cohort()) : Optional.empty())) {
            assertTrue(capture.capture(CatalogueCohortCli.parse(arguments("capture"))).isEmpty());
            var writer = new Thread(() -> {
                try (var cycle = coordination.writer(true)) {
                    complete.set(true);
                    committed.countDown();
                } catch (Exception failure) { throw new RuntimeException(failure); }
            });
            writer.start();
            assertTrue(committed.await(2, java.util.concurrent.TimeUnit.SECONDS));
            writer.join(2000);
            assertEquals(cohort(), capture.capture(CatalogueCohortCli.parse(arguments("capture"))).orElseThrow());
            var clock = new java.util.concurrent.atomic.AtomicLong();
            var competing = new CatalogueCaptureCoordinator(root, 1000000, clock::get,
                    millis -> clock.addAndGet(millis * 1000000));
            assertThrows(CatalogueCaptureWait.class, competing::writer);
        }
        try (var next = coordination.writer()) { assertNotNull(next); }
    }
    @Test void admissionAndRetryShareOneDeadline() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var capture = new CatalogueCohortCli.Capture() {
            public AutoCloseable admit(CatalogueCaptureDeadline deadline) {
                clock.addAndGet(90000000);
                return () -> {};
            }
            public Optional<CatalogueGenerationView.Cohort> capture(CatalogueCohortCli.Configuration config) {
                attempts.incrementAndGet();
                return Optional.empty();
            }
        };
        assertThrows(CatalogueCaptureWait.class, () -> CatalogueCohortCli.run(arguments("capture"), capture,
                line -> fail("no publication"), 100000000, clock::get,
                millis -> clock.addAndGet(millis * 1000000)));
        assertEquals(100000000, clock.get());
        assertEquals(1, attempts.get());
        assertFalse(Files.exists(root.resolve("batch.manifest")));
    }
    @Test void normalWaitHasExitFourAndFatalIoEscapes() throws Exception {
        var errors = new ArrayList<String>();
        assertEquals(4, CatalogueCohortCli.exitCode(() -> { throw new CatalogueCaptureWait(); }, errors::add));
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).startsWith("WAIT:"));
        var fatal = new IOException("journal integrity");
        assertSame(fatal, assertThrows(IOException.class, () -> CatalogueCohortCli.exitCode(
                () -> { throw fatal; }, line -> fail("fatal error must not be reported as WAIT"))));
    }
    @Test void fatalIoIsNeverRetriedEvenWithWaitText() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var fatal = new IOException("WAIT: fatal journal failure");
        assertSame(fatal, assertThrows(IOException.class, () -> CatalogueCohortCli.run(arguments("capture"),
                config -> { attempts.incrementAndGet(); throw fatal; }, line -> {},
                200000000, () -> 0, millis -> fail("fatal error must not wait"))));
        assertEquals(1, attempts.get());
        assertFalse(Files.exists(root.resolve("batch.manifest")));
    }
    @Test void absentStatusAndMalformedConfigNeverConnect() throws Exception {
        assertThrows(IOException.class, () -> CatalogueCohortCli.run(arguments("status"),
            config -> fail("status must never connect"), line -> {}));
        for (int field : List.of(1, 3, 9, 10, 11, 12)) {
            var args = arguments("capture");
            args[field] = "invalid";
            assertThrows(Exception.class, () -> CatalogueCohortCli.run(args,
                config -> fail("invalid configuration connected"), line -> {}));
        }
    }
    @Test void immutableContextMismatchDoesNotRecapture() throws Exception {
        CatalogueCohortCli.run(arguments("capture"), config -> Optional.of(cohort()), line -> {});
        var args = arguments("capture");
        args[5] = "another-governor";
        assertThrows(IOException.class, () -> CatalogueCohortCli.run(args,
            config -> fail("mismatch must not recapture"), line -> {}));
    }
}
