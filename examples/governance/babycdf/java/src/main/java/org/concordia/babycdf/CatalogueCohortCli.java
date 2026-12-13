// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

/** Explicit capture/status boundary; consumers never select a fresh generation. */
public final class CatalogueCohortCli {
    record Configuration(String operation, int port, String owner, String implementationPackage,
            String demoPackage, String governor, String user, Path journal, Path manifest,
            CatalogueCohortManifest.Context context) { }
    @FunctionalInterface interface Capture {
        Optional<CatalogueGenerationView.Cohort> capture(Configuration configuration) throws Exception;
    }
    private CatalogueCohortCli() { }
    static Configuration parse(String[] args) throws IOException {
        if ((args.length != 13 && args.length != 14) || !(args[0].equals("capture") || args[0].equals("status")))
            throw new IOException("BLOCKED: cohort requires capture|status port owner impl demo governor user journal manifest kind zero-based-index size ALL");
        int port = Integer.parseInt(args[1]);
        if (port < 1 || port > 65535 || args[2].isBlank() || args[5].isBlank() || args[6].isBlank())
            throw new IOException("BLOCKED: explicit cohort connection identities required");
        if (!args[9].equals("proposals") && !args[9].equals("milestones"))
            throw new IOException("BLOCKED: cohort kind must be proposals or milestones");
        if (!args[12].equals("ALL")) throw new IOException("BLOCKED: only explicit ALL cohort scope is supported");
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, args[5], args[2],
                args[4], args[3], args[9], Integer.parseInt(args[10]), Integer.parseInt(args[11]), args[12]);
        Path journal = IntakeLedger.validateJournal(Path.of(args[7]));
        Path manifest = Path.of(args[8]).toAbsolutePath();
        Path parent = manifest.getParent();
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent))
            throw new IOException("BLOCKED: existing nonsymlink cohort directory required");
        return new Configuration(args[0], port, args[2], args[3], args[4], args[5], args[6], journal, manifest, context);
    }
    static void run(String[] args, Capture capture, java.util.function.Consumer<String> log) throws Exception {
        var config = parse(args);
        if (Files.exists(config.manifest(), LinkOption.NOFOLLOW_LINKS)) {
            report(CatalogueCohortManifest.read(config.manifest(), config.context()), log);
            return;
        }
        if (config.operation().equals("status")) throw new IOException("BLOCKED: cohort not captured; capture after completed FULL generation");
        Optional<CatalogueGenerationView.Cohort> cohort;
        if (args.length == 14) {
            Path seed = Path.of(args[13]).toAbsolutePath();
            var context = config.context();
            var seedContext = new CatalogueCohortManifest.Context(context.repository(), context.governor(), context.owner(),
                    context.demoPackage(), context.implementationPackage(), context.batchKind(), 0, 1, context.filterScope());
            if (Files.exists(seed, LinkOption.NOFOLLOW_LINKS)) {
                cohort = Optional.of(CatalogueCohortManifest.read(seed, seedContext).cohort());
            } else {
                cohort = capture.capture(config);
                if (cohort.isPresent()) CatalogueCohortManifest.persist(seed,
                        CatalogueCohortManifest.create(seedContext, cohort.get()));
            }
        } else cohort = capture.capture(config);
        if (cohort.isEmpty()) throw new IOException("WAIT: catalogue generation is incomplete or changed; no manifest published");
        var manifest = CatalogueCohortManifest.create(config.context(), cohort.get());
        CatalogueCohortManifest.persist(config.manifest(), manifest);
        report(manifest, log);
    }
    private static void report(CatalogueCohortManifest.Manifest manifest, java.util.function.Consumer<String> log) {
        log.accept("cohort=" + manifest.identity() + " generation=" + manifest.cohort().checkpoint().generation()
                + " checkpoint=" + manifest.cohort().checkpoint().cid() + " members=" + manifest.cohort().sources().size()
                + " selected=" + manifest.cohort().page(manifest.context().batchIndex(), manifest.context().batchSize()).size());
    }
    public static void main(String[] args) throws Exception {
        run(args, config -> {
            var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, config.owner(), java.util.Set.of(),
                    java.util.Set.copyOf(java.util.List.of(config.implementationPackage(), config.demoPackage())));
            try (var connection = new SourceCatalogueLedger(config.port(), config.owner(), config.implementationPackage(),
                         config.demoPackage(), config.user(), config.journal());
                 var catalogue = factory.catalogue(config.owner(), config.demoPackage(), config.implementationPackage(),
                         config.user(), config.journal(), connection.workerRpc())) {
                catalogue.requireCohortContext(config.context());
                var captured = catalogue.captureCohort(200);
                if (captured.isEmpty()) return Optional.empty();
                var selected = new java.util.ArrayList<CatalogueGenerationView.Source>();
                var expected = config.context().batchKind().equals("proposals")
                        ? SourceObservation.Kind.PROPOSAL : SourceObservation.Kind.MILESTONE;
                var cohort = captured.get();
                for (int offset = 0; offset < cohort.sources().size(); offset += 50) {
                    var page = cohort.sources().subList(offset, Math.min(offset + 50, cohort.sources().size()));
                    var stored = catalogue.items(page.stream().map(CatalogueGenerationView.Source::number)
                            .collect(java.util.stream.Collectors.toSet()));
                    for (var source : page) {
                        var item = stored.get(source.number());
                        if (item == null || !catalogue.currentCohortSource(source)) return Optional.empty();
                        if (item.observation().kind() == expected) selected.add(source);
                    }
                }
                var verified = catalogue.captureCohort(200);
                if (verified.isEmpty() || !verified.get().equals(cohort)) return Optional.empty();
                return Optional.of(new CatalogueGenerationView.Cohort(cohort.checkpoint(), selected));
            }
        }, System.out::println);
    }
}
