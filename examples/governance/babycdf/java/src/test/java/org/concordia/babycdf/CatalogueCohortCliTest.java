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
        var failure = assertThrows(IOException.class, () -> CatalogueCohortCli.run(arguments("capture"),
            config -> Optional.empty(), line -> fail("no completed manifest")));
        assertTrue(failure.getMessage().startsWith("WAIT:"));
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
