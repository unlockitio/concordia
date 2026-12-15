// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.List;

record ProposalRange(long first, long last) {
    ProposalRange {
        if (first < 1 || last < first) throw new IllegalArgumentException("invalid proposal range");
    }

    static long positive(String value) {
        if (value == null || !value.matches("[1-9][0-9]*"))
            throw new IllegalArgumentException("positive canonical integer required");
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("integer exceeds supported range", invalid); }
    }

    static ProposalRange batch(String index, String size) {
        long i = positive(index), n = positive(size);
        try { return new ProposalRange(Math.addExact(Math.multiplyExact(i - 1, n), 1), Math.multiplyExact(i, n)); }
        catch (ArithmeticException overflow) { throw new IllegalArgumentException("proposal range exceeds supported range", overflow); }
    }

    boolean contains(long number) { return number >= first && number <= last; }

    List<CatalogueGenerationView.Source> select(List<CatalogueGenerationView.Source> observed) {
        return observed.stream().filter(source -> contains(source.number())).toList();
    }
}
