// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

final class VoteImporterWorker implements AutoCloseable {
    interface Votes {
        CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException;
        void importVotes(CatalogueGenerationView.Source source) throws IOException;
    }
    private final CatalogueWorkerProgress progress;
    private final CatalogueCohortManifest.SourceVerifier current;
    private final Votes votes;
    VoteImporterWorker(Path path, CatalogueCohortManifest.Manifest manifest,
            CatalogueCohortManifest.SourceVerifier current, Votes votes) throws IOException {
        this.current = Objects.requireNonNull(current);
        this.votes = Objects.requireNonNull(votes);
        progress = new CatalogueWorkerProgress(path, manifest, WorkerRole.VOTE_IMPORTER);
    }
    int step(int budget) throws IOException {
        return progress.run(budget, current, new CatalogueWorkerProgress.Effects() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException {
                return votes.proof(source);
            }
            public void apply(CatalogueGenerationView.Source source) throws IOException {
                if (current.current(source)) votes.importVotes(source);
            }
        });
    }
    public void close() throws IOException { progress.close(); }
}
