// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Opens only the immutable cohort, leaving vote import and attestation to their workers. */
final class RoundOpenerWorker implements AutoCloseable {
    private final CatalogueWorkerProgress progress;
    private final CatalogueCohortManifest.SourceVerifier current;
    @FunctionalInterface interface Collection {
        void collect(CatalogueGenerationView.Source source) throws IOException;
    }
    private final Collection collection;
    private final SourceOpenerQueue queue;
    private final SourceOpenerQueue.Ledger ledger;
    private CatalogueCohortManifest.SourceVerifier disposition = source -> false;
    private int openingBudget = 50;
    private int newOpenings;
    int newOpenings() { return newOpenings; }
    RoundOpenerWorker openingBudget(int budget) {
        if (budget < 1) throw new IllegalArgumentException("positive opening budget required");
        openingBudget = budget;
        return this;
    }

    RoundOpenerWorker administrativeProof(CatalogueCohortManifest.SourceVerifier proof) {
        disposition = Objects.requireNonNull(proof);
        return this;
    }

    RoundOpenerWorker(Path progressFile, CatalogueCohortManifest.Manifest manifest,
            CatalogueCohortManifest.SourceVerifier current, SourceOpenerScheduler scheduler,
            SourceOpenerQueue queue, SourceOpenerQueue.Ledger ledger, Path amendments) throws IOException {
        this(progressFile, manifest, current, source -> scheduler.batchCycleOfKind(Set.of(source.number()),
                amendments, manifest.context().batchKind().equals("milestones")), queue, ledger, amendments);
    }

    RoundOpenerWorker(Path progressFile, CatalogueCohortManifest.Manifest manifest,
            CatalogueCohortManifest.SourceVerifier current, Collection collection,
            SourceOpenerQueue queue, SourceOpenerQueue.Ledger ledger, Path amendments) throws IOException {
        this.current = Objects.requireNonNull(current);
        this.collection = Objects.requireNonNull(collection);
        this.queue = Objects.requireNonNull(queue);
        this.ledger = Objects.requireNonNull(ledger);
        String kind = manifest.context().batchKind();
        if (!Set.of("proposals", "milestones").contains(kind))
            throw new IOException("round-opener requires an explicit proposals or milestones cohort");
        progress = new CatalogueWorkerProgress(progressFile, manifest, WorkerRole.ROUND_OPENER);
    }

    int step(int budget) throws IOException {
        return progress.run(budget, current, new CatalogueWorkerProgress.Effects() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException {
                var rows = queue.snapshot().stream().filter(row -> matches(source, row.binding())).toList();
                if (rows.isEmpty()) return disposition.current(source)
                        ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
                boolean pending = false;
                for (var row : rows) {
                    var found = ledger.proof(row.binding(), queue.persistedDeadline(row.binding().roundId()));
                    if (found.isPresent()) {
                        if (!found.get().roundId().equals(row.binding().roundId())
                                || !found.get().bindingDigest().equals(SourceOpenerQueue.digest(row.binding())))
                            throw new IOException("cohort round receipt binding mismatch");
                    } else {
                        if (row.state() == SourceOpenerQueue.State.submission_uncertain)
                            return CatalogueWorkerProgress.Proof.UNKNOWN;
                        pending = true;
                    }
                }
                return pending ? CatalogueWorkerProgress.Proof.NOT_APPLIED : CatalogueWorkerProgress.Proof.APPLIED;
            }
            public void apply(CatalogueGenerationView.Source source) throws IOException {
                if (!current.current(source)) return;
                try { collection.collect(source); }
                catch (SourceHttpFailure unavailable) { return; }
                if (!current.current(source)) return;
                var scope = queue.snapshot().stream().filter(row -> matches(source, row.binding()))
                        .map(row -> row.binding().roundId()).collect(Collectors.toSet());
                if (!scope.isEmpty()) {
                    int opened = 0;
                    for (int attempt = 0; attempt < 50 && opened < openingBudget; attempt++) {
                        if (queue.snapshot().stream().noneMatch(row -> scope.contains(row.binding().roundId())
                                && row.state() == SourceOpenerQueue.State.queued)) break;
                        String outcome = queue.tickScoped(scope);
                        if (outcome.equals("opened")) { opened++; newOpenings++; }
                        if (outcome.equals("idle") || outcome.equals("proof-pending")) break;
                    }
                }
            }
        });
    }

    private static boolean matches(CatalogueGenerationView.Source source, SourceOpenerQueue.Binding binding) {
        return binding.number() == source.number() && binding.credentialCid().equals(source.contractId())
                && binding.fingerprint().equals(source.fingerprint());
    }

    @Override public void close() throws IOException { progress.close(); }
}
