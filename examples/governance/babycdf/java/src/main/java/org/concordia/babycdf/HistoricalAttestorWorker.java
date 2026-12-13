// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

final class HistoricalAttestorWorker implements AutoCloseable {
    private final CatalogueWorkerProgress progress;
    private final CatalogueCohortManifest.SourceVerifier current;
    private final HistoricalDecisionReplay replay;
    @FunctionalInterface interface ReceiptProof {
        CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException;
    }
    private final ReceiptProof receipts;
    private final Set<Long> selected;

    HistoricalAttestorWorker(Path file, CatalogueCohortManifest.Manifest manifest,
            CatalogueCohortManifest.SourceVerifier current, HistoricalDecisionReplay replay,
            ReceiptProof receipts, Set<Long> selected) throws IOException {
        this.current = Objects.requireNonNull(current);
        this.replay = Objects.requireNonNull(replay);
        this.receipts = Objects.requireNonNull(receipts);
        this.selected = selected == null ? null : Set.copyOf(selected);
        progress = new CatalogueWorkerProgress(file, manifest, WorkerRole.HISTORICAL_ATTESTOR);
    }

    int step(int budget) throws IOException {
        return progress.run(budget, source -> (selected == null || selected.contains(source.number()))
                && current.current(source), new CatalogueWorkerProgress.Effects() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException {
                return receipts.proof(source);
            }
            public void apply(CatalogueGenerationView.Source source) throws IOException {
                if (current.current(source)) replay.selectedStep(java.util.List.of(source.number()));
            }
        });
    }

    @Override public void close() throws IOException { progress.close(); }
}
