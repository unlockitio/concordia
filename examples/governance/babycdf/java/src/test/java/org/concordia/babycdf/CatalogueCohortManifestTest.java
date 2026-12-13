// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueCohortManifestTest {
    @TempDir Path root;
    private static CatalogueCohortManifest.Context context() {
        return new CatalogueCohortManifest.Context("repo", "governor", "owner", "a".repeat(64),
                "b".repeat(64), "all", 0, 50, "ALL");
    }
    private static CatalogueGenerationView.Cohort cohort(long generation, String cid) {
        return new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp-" + generation, generation, "c".repeat(64), false, true),
                List.of(new CatalogueGenerationView.Source(1, cid, "d".repeat(64))));
    }
    @Test void restartPreservesMembershipAcrossNewGenerationAndHoldsStaleReference() throws Exception {
        var path = root.resolve("batch");
        var original = CatalogueCohortManifest.create(context(), cohort(1, "old-source"));
        CatalogueCohortManifest.persist(path, original);
        var resumed = CatalogueCohortManifest.read(path, context());
        assertEquals(original, resumed);
        assertEquals(original.cohort().sources(), CatalogueCohortManifest.held(resumed, source -> false));
        var newer = CatalogueCohortManifest.create(context(), cohort(2, "new-source"));
        assertThrows(IOException.class, () -> CatalogueCohortManifest.persist(path, newer));
        assertEquals(original, CatalogueCohortManifest.read(path, context()));
        CatalogueCohortManifest.persist(root.resolve("explicit-new-batch"), newer);
        assertNotEquals(original.identity(), newer.identity());
    }
    @Test void repeatedPublicationIsIdempotentAndIntegrityIsChecked() throws Exception {
        var path = root.resolve("batch");
        var manifest = CatalogueCohortManifest.create(context(), cohort(1, "source"));
        CatalogueCohortManifest.persist(path, manifest);
        byte[] before = Files.readAllBytes(path);
        CatalogueCohortManifest.persist(path, manifest);
        assertArrayEquals(before, Files.readAllBytes(path));
        before[before.length - 1] ^= 1;
        Files.write(path, before);
        assertThrows(IOException.class, () -> CatalogueCohortManifest.read(path, context()));
    }
    @Test void contextMismatchAndSymlinkFailClosed() throws Exception {
        var path = root.resolve("batch");
        CatalogueCohortManifest.persist(path, CatalogueCohortManifest.create(context(), cohort(1, "source")));
        var wrong = new CatalogueCohortManifest.Context("other", "governor", "owner", "a".repeat(64),
                "b".repeat(64), "all", 0, 50, "ALL");
        assertThrows(IOException.class, () -> CatalogueCohortManifest.read(path, wrong));
        var link = root.resolve("link");
        Files.createSymbolicLink(link, path);
        assertThrows(IOException.class, () -> CatalogueCohortManifest.read(link, context()));
    }
}
