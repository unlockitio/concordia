// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** Catalogue ingestion only: this composition has no agenda, vote or execution adapter. */
public final class CatalogueWorker implements AutoCloseable {
    static final class SourceFetchFailure extends IOException {
        SourceFetchFailure(IOException cause) { super("source fetch deferred", cause); }
    }
    private final SourceCatalogueLedger ledger;
    private final JavaSourceIngestion ingestion;
    private final Consumer<String> log;
    private SourceCatalogueLedger connection;
    CatalogueWorker(SourceCatalogueLedger ledger, JavaSourceIngestion.Discovery discovery, Consumer<String> log) {
        this.ledger = Objects.requireNonNull(ledger);
        this.log = Objects.requireNonNull(log);
        ingestion = new JavaSourceIngestion(ledger, checkpoint -> {
            try { return discovery.next(checkpoint); }
            catch (IOException failure) {
                if (Thread.currentThread().isInterrupted()) throw failure;
                throw new SourceFetchFailure(failure);
            }
        }, log);
    }
    CatalogueWorker connection(SourceCatalogueLedger connection) { this.connection = connection; return this; }
    public void run(IntakeLifecycle lifecycle, Path journal, long interval, Intake.Pause pause)
            throws IOException, InterruptedException {
        if (lifecycle != IntakeLifecycle.FULL && lifecycle != IntakeLifecycle.INCREMENTAL)
            throw new IllegalArgumentException("cataloguer requires FULL or INCREMENTAL");
        if (interval < 30000 || interval > 3600000) throw new IllegalArgumentException("invalid source interval");
        Path validated = IntakeLedger.validateJournal(journal);
        try (var channel = FileChannel.open(validated.resolve("cataloguer.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock;
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException busy) { throw new IOException("cataloguer writer already owns journal", busy); }
            if (lock == null) throw new IOException("cataloguer writer already owns journal");
            try (lock) {
                if (lifecycle == IntakeLifecycle.INCREMENTAL && !ledger.completedGeneration())
                    log.accept("[Cataloguer] initial generation bootstrap/resume; catalogue-only");
                int fetchFailures = 0;
                var coordination = CatalogueCaptureCoordinator.forJournal(validated);
                do {
                    try (var cycle = coordination.writer(ledger.completedHighWater().isEmpty())) {
                        ingestion.completeSweep();
                        fetchFailures = 0;
                        var cohort = ledger.captureCohort(200);
                        if (cohort.isEmpty()) throw new IOException("completed generation changed; WAIT");
                        log.accept("[Cataloguer] generation=" + cohort.get().checkpoint().generation()
                                + " complete sources=" + cohort.get().sources().size());
                    } catch (SourceFetchFailure failure) {
                        if (lifecycle != IntakeLifecycle.INCREMENTAL || ++fetchFailures > 3) throw failure;
                        if (failure.getCause() instanceof SourceHttpFailure http && http.suspended) throw failure;
                        long delay = Math.min(3600000, interval * (1L << (fetchFailures - 1)));
                        if (failure.getCause() instanceof SourceHttpFailure http)
                            delay = Math.max(delay, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(http.delayNanos));
                        log.accept("[Cataloguer] source fetch retry=" + fetchFailures + " delayMillis=" + delay);
                        pause.sleep(delay);
                        continue;
                    } catch (IOException failure) {
                        log.accept("[Cataloguer] generation incomplete: " + failure.getClass().getSimpleName());
                        throw failure;
                    }
                    if (lifecycle == IntakeLifecycle.FULL) return;
                    pause.sleep(interval);
                } while (!Thread.currentThread().isInterrupted());
            }
        }
    }
    public Optional<CatalogueCohortManifest.Manifest> captureBatch(Path target,
            CatalogueCohortManifest.Context context, int pageBudget) throws IOException {
        ledger.requireCohortContext(context);
        if (!context.filterScope().equals("ALL"))
            throw new IOException("catalogue cohort capture currently requires explicit ALL scope; no filter was applied");
        if (java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return Optional.of(CatalogueCohortManifest.read(target, context));
        var cohort = ledger.captureCohort(pageBudget);
        if (cohort.isEmpty()) return Optional.empty();
        var manifest = CatalogueCohortManifest.create(context, cohort.get());
        CatalogueCohortManifest.persist(target, manifest);
        return Optional.of(manifest);
    }
    public java.util.List<CatalogueGenerationView.Source> held(CatalogueCohortManifest.Manifest manifest)
            throws IOException {
        ledger.requireCohortContext(manifest.context());
        return CatalogueCohortManifest.held(manifest, ledger::currentCohortSource);
    }
    public void close() {
        ledger.close();
        if (connection != null) connection.close();
    }
}
