package org.concordia.babycdf;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class IntakeBatchPartition {
    public static final int DEFAULT_BATCH_SIZE = 50;
    public static final int MAX_BATCH_SIZE = 1000;

    private final String kind;
    private final List<Long> orderedNumbers;
    private final int batchSize;
    private final String snapshotDigest;

    public IntakeBatchPartition(String kind, Collection<Long> numbers,
                                Map<Long, Instant> updatedAt, int batchSize) {
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE)
            throw new IllegalArgumentException("batchSize must be in valid range 1.." + MAX_BATCH_SIZE);
        if (kind == null || kind.isBlank())
            throw new IllegalArgumentException("kind must be nonblank");
        if (numbers == null) throw new IllegalArgumentException("numbers must not be null");
        if (updatedAt == null) throw new IllegalArgumentException("updated_at must not be null");
        this.kind = kind;
        var ordered = new ArrayList<Long>();
        var seen = new HashSet<Long>();
        for (Long number : numbers) {
            if (number == null) throw new IllegalArgumentException("source number must not be null");
            if (!seen.add(number)) throw new IllegalArgumentException("duplicate source number: " + number);
            if (updatedAt.get(number) == null)
                throw new IllegalArgumentException("missing updated_at for source number: " + number);
            ordered.add(number);
        }
        ordered.sort(Comparator.comparing((Long number) -> updatedAt.get(number)).thenComparingLong(Long::longValue));
        this.orderedNumbers = List.copyOf(ordered);
        this.batchSize = batchSize;
        this.snapshotDigest = digest(kind);
    }

    public int batchCount() {
        return orderedNumbers.isEmpty() ? 0 : 1 + (orderedNumbers.size() - 1) / batchSize;
    }

    public List<Long> batch(int index) {
        int count = batchCount();
        if (index < 1 || index > count) {
            String range = count == 0 ? "no valid batch indexes (0 batches)" : "valid range 1.." + count;
            throw new IllegalArgumentException("batch index " + index + ": " + range);
        }
        int start = (index - 1) * batchSize;
        int length = Math.min(batchSize, orderedNumbers.size() - start);
        return orderedNumbers.subList(start, start + length);
    }

    public List<Long> oldestBatch() {
        return batch(1);
    }

    public List<Long> newestBatch() {
        return batch(batchCount());
    }

    public List<Integer> defaultSelection() {
        int count = batchCount();
        return count == 0 ? List.of() : count == 1 ? List.of(1) : List.of(1, count);
    }

    public String kind() {
        return kind;
    }

    public String snapshotDigest() {
        return snapshotDigest;
    }

    private String digest(String kind) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] versionBytes = "batch-partition-v1".getBytes(StandardCharsets.UTF_8);
            updateInt(digest, versionBytes.length);
            digest.update(versionBytes);
            byte[] kindBytes = kind.getBytes(StandardCharsets.UTF_8);
            updateInt(digest, kindBytes.length);
            digest.update(kindBytes);
            updateInt(digest, batchSize);
            updateInt(digest, orderedNumbers.size());
            for (long number : orderedNumbers) {
                for (int shift = 56; shift >= 0; shift -= 8)
                    digest.update((byte) (number >>> shift));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    private static void updateInt(MessageDigest digest, int value) {
        for (int shift = 24; shift >= 0; shift -= 8)
            digest.update((byte) (value >>> shift));
    }
}
