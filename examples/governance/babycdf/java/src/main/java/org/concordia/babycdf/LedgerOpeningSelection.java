// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.List;

final class LedgerOpeningSelection {
    @FunctionalInterface interface Reader {
        List<CatalogueGenerationView.Source> sources(String kind) throws IOException;
    }
    private LedgerOpeningSelection() { }
    static List<CatalogueGenerationView.Source> capture(OpeningSelection selection, Reader reader) throws IOException {
        return selection.select(reader.sources(selection.kind()));
    }
}
