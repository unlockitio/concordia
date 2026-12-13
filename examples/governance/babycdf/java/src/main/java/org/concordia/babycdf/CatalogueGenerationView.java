// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** A verified completed-checkpoint capture, not historical generation membership. */
public final class CatalogueGenerationView {
    public record Checkpoint(String cid, long generation, String fingerprint,
                             boolean inProgress, boolean completedFull) {
        public Checkpoint {
            Objects.requireNonNull(cid);
            Objects.requireNonNull(fingerprint);
            if (cid.isBlank() || generation < 0 || !fingerprint.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("invalid checkpoint");
        }
    }
    public record Source(long number, String contractId, String fingerprint) {
        public Source {
            Objects.requireNonNull(contractId);
            Objects.requireNonNull(fingerprint);
            if (number <= 0 || contractId.isBlank() || !fingerprint.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("invalid cohort source");
        }
    }
    public record Page(List<Source> sources, String nextToken) {
        public Page {
            sources = List.copyOf(sources);
            Objects.requireNonNull(nextToken);
            if (sources.size() > 50) throw new IllegalArgumentException("cohort page exceeds 50");
        }
    }
    public record Cohort(Checkpoint checkpoint, List<Source> sources) {
        public Cohort {
            Objects.requireNonNull(checkpoint);
            sources = List.copyOf(sources);
            if (checkpoint.inProgress() || !checkpoint.completedFull())
                throw new IllegalArgumentException("incomplete catalogue");
            if (sources.stream().map(Source::number).distinct().count() != sources.size()
                    || !sources.equals(sources.stream().sorted(Comparator.comparingLong(Source::number)).toList()))
                throw new IllegalArgumentException("cohort must have unique ordered sources");
        }
        public List<Source> page(int index, int size) {
            if (index < 0 || size < 1 || size > 50) throw new IllegalArgumentException("invalid cohort page");
            long start = (long) index * size;
            if (start >= sources.size()) return List.of();
            return sources.subList((int) start, (int) Math.min(start + size, sources.size()));
        }
    }
    public interface Reader {
        Checkpoint checkpoint() throws IOException;
        Page page(String token, int limit) throws IOException;
    }
    private CatalogueGenerationView() { }

    /** Empty means WAIT; no partial capture is published when the budget is exhausted. */
    public static Optional<Cohort> capture(Reader reader, int pageBudget) throws IOException {
        Objects.requireNonNull(reader);
        if (pageBudget < 1) throw new IllegalArgumentException("positive page budget required");
        Checkpoint before = reader.checkpoint();
        if (before.inProgress() || !before.completedFull()) return Optional.empty();
        var sources = new java.util.ArrayList<Source>();
        var seen = new java.util.HashSet<String>();
        String token = "";
        for (int page = 0; page < pageBudget; page++) {
            if (!seen.add(token)) throw new IOException("cohort cursor did not advance");
            Page fetched = reader.page(token, 50);
            sources.addAll(fetched.sources());
            token = fetched.nextToken();
            if (token.isEmpty()) {
                Checkpoint after = reader.checkpoint();
                if (!before.equals(after) || after.inProgress()) return Optional.empty();
                try {
                    return Optional.of(new Cohort(before,
                            sources.stream().sorted(Comparator.comparingLong(Source::number)).toList()));
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("invalid completed cohort", invalid);
                }
            }
        }
        return Optional.empty();
    }
}
