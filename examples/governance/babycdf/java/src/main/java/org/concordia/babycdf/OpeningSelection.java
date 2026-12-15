// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.List;

record OpeningSelection(String kind, ProposalRange range) {
    static OpeningSelection parse(String kind, String... flags) {
        if (!List.of("proposals", "milestones").contains(kind))
            throw new IllegalArgumentException("explicit proposals or milestones required");
        if (flags.length == 1 && flags[0].equals("--all")) return new OpeningSelection(kind, null);
        if (flags.length == 4 && kind.equals("proposals") && flags[0].equals("--batch") && flags[2].equals("--size"))
            return new OpeningSelection(kind, ProposalRange.batch(flags[1], flags[3]));
        throw new IllegalArgumentException("Use proposals --batch INDEX --size N or KIND --all; --limit is retired and PR ranges do not apply to milestones");
    }
    List<CatalogueGenerationView.Source> select(List<CatalogueGenerationView.Source> observed) {
        if (observed.size() > 10000) throw new IllegalArgumentException("opening inventory bound exceeded; no selection performed");
        var snapshot = List.copyOf(observed);
        return range == null ? snapshot : range.select(snapshot);
    }
}
