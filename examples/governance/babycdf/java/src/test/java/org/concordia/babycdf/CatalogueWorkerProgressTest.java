// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueWorkerProgressTest {
    @TempDir Path root;
    private CatalogueCohortManifest.Manifest manifest() throws Exception {
        var context = new CatalogueCohortManifest.Context("repo", "governor", "owner", "a".repeat(64),
                "b".repeat(64), "all", 0, 50, "ALL");
        var sources = java.util.stream.LongStream.rangeClosed(1, 5).mapToObj(number ->
                new CatalogueGenerationView.Source(number, "source-" + number, "c".repeat(64))).toList();
        return CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "d".repeat(64), false, true), sources));
    }
    @Test void secondOwnerIsRejectedBeforeAnyTickOrStateReplacement() throws Exception {
        var path = root.resolve("exclusive");
        var manifest = manifest();
        try (var owner = new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER)) {
            byte[] before = java.nio.file.Files.readAllBytes(path);
            assertThrows(IOException.class, () -> new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER));
            assertArrayEquals(before, java.nio.file.Files.readAllBytes(path));
            owner.run(1, source -> false, new CatalogueWorkerProgress.Effects() {
                public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) { fail("held source proof"); return null; }
                public void apply(CatalogueGenerationView.Source source) { fail("held source effect"); }
            });
            byte[] progressed = java.nio.file.Files.readAllBytes(path);
            assertThrows(IOException.class, () -> new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER));
            assertArrayEquals(progressed, java.nio.file.Files.readAllBytes(path));
        }
        try (var next = new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER)) {
            assertEquals(CatalogueWorkerProgress.State.HELD, next.states().get(0));
            next.close();
            next.close();
        }
    }

    @Test void constructorFailureReleasesSidecarAndSymlinkIsRejected() throws Exception {
        var path = root.resolve("broken");
        java.nio.file.Files.writeString(path, "invalid progress");
        assertThrows(IOException.class, () -> new CatalogueWorkerProgress(path, manifest(), WorkerRole.ROUND_OPENER));
        assertThrows(IOException.class, () -> new CatalogueWorkerProgress(path, manifest(), WorkerRole.ROUND_OPENER));
        try (var channel = java.nio.channels.FileChannel.open(root.resolve("broken.lock"),
                java.nio.file.StandardOpenOption.WRITE); var lock = channel.tryLock()) {
            assertNotNull(lock);
        }
        var link = root.resolve("unsafe.lock");
        java.nio.file.Files.createSymbolicLink(link, path);
        assertThrows(IOException.class, () -> new CatalogueWorkerProgress(root.resolve("unsafe"), manifest(), WorkerRole.ROUND_OPENER));
    }

    @Test void heldFirstMemberDoesNotStarveLaterMembersAndRolesStayIndependent() throws Exception {
        var manifest = manifest();
        var applied = new HashSet<Long>();
        var effects = new CatalogueWorkerProgress.Effects() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) {
                return applied.contains(source.number()) ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
            }
            public void apply(CatalogueGenerationView.Source source) { assertTrue(applied.add(source.number())); }
        };
        var progress = new CatalogueWorkerProgress(root.resolve("opener"), manifest, WorkerRole.ROUND_OPENER);
        assertEquals(2, progress.run(2, source -> source.number() != 1, effects));
        progress.close();
        progress = new CatalogueWorkerProgress(root.resolve("opener"), manifest, WorkerRole.ROUND_OPENER);
        progress.run(2, source -> source.number() != 1, effects);
        progress.run(2, source -> source.number() != 1, effects);
        assertEquals(Set.of(2L, 3L, 4L, 5L), applied);
        assertEquals(CatalogueWorkerProgress.State.HELD, progress.states().get(0));
        var other = new CatalogueWorkerProgress(root.resolve("importer"), manifest, WorkerRole.VOTE_IMPORTER);
        assertTrue(other.states().stream().allMatch(state -> state == CatalogueWorkerProgress.State.PENDING));
        assertThrows(IOException.class, () -> new CatalogueWorkerProgress(root.resolve("opener"), manifest, WorkerRole.VOTE_IMPORTER));
        other.close();
        progress.close();
    }
    @Test void crashAfterEffectReconcilesProofWithoutBlindResubmissionOrOmission() throws Exception {
        var manifest = manifest();
        var applied = new HashSet<Long>();
        var effects = new CatalogueWorkerProgress.Effects() {
            boolean crash = true;
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) {
                return applied.contains(source.number()) ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
            }
            public void apply(CatalogueGenerationView.Source source) throws IOException {
                assertTrue(applied.add(source.number()));
                if (crash) { crash = false; throw new IOException("crash after authoritative effect"); }
            }
        };
        var path = root.resolve("progress");
        var progress = new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER);
        assertThrows(IOException.class, () -> progress.run(2, source -> true, effects));
        progress.close();
        var resumed = new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER);
        assertEquals(CatalogueWorkerProgress.State.IN_FLIGHT, resumed.states().get(0));
        resumed.run(5, source -> true, effects);
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), applied);
        assertTrue(resumed.states().stream().allMatch(state -> state == CatalogueWorkerProgress.State.COMPLETED));
        resumed.close();
        try (var next = new CatalogueWorkerProgress(path, manifest, WorkerRole.ROUND_OPENER)) {
            assertTrue(next.states().stream().allMatch(state -> state == CatalogueWorkerProgress.State.COMPLETED));
        }
    }
    @Test void unknownProofStaysInFlightButDoesNotStarveLaterMembers() throws Exception {
        var progress = new CatalogueWorkerProgress(root.resolve("progress"), manifest(), WorkerRole.ROUND_OPENER);
        var sends = new HashMap<Long, Integer>();
        var effects = new CatalogueWorkerProgress.Effects() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) {
                return source.number() == 1 ? CatalogueWorkerProgress.Proof.UNKNOWN : CatalogueWorkerProgress.Proof.APPLIED;
            }
            public void apply(CatalogueGenerationView.Source source) { sends.merge(source.number(), 1, Integer::sum); }
        };
        progress.run(5, source -> true, effects);
        progress.run(5, source -> true, effects);
        assertEquals(1, sends.get(1L));
        assertEquals(5, sends.size());
        assertEquals(CatalogueWorkerProgress.State.IN_FLIGHT, progress.states().get(0));
        progress.close();
    }
}
