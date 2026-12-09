package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;

class IntakeBatchPartitionTest {
    private static List<Long> numbers(int count) {
        return LongStream.rangeClosed(1, count).boxed().toList();
    }

    private static Map<Long, Instant> times(List<Long> numbers) {
        Map<Long, Instant> result = new HashMap<>();
        for (long number : numbers) result.put(number, Instant.EPOCH.plusSeconds(number));
        return result;
    }

    private static IntakeBatchPartition partition(int count) {
        var numbers = numbers(count);
        return new IntakeBatchPartition("proposal", numbers, times(numbers), 50);
    }

    @Test void partitions754Into16BatchesWithFourInLast() {
        var partition = partition(754);
        assertEquals(16, partition.batchCount());
        assertEquals(numbers(50), partition.oldestBatch());
        assertEquals(LongStream.rangeClosed(51, 100).boxed().toList(), partition.batch(2));
        assertEquals(List.of(751L, 752L, 753L, 754L), partition.newestBatch());
        for (int i = 1; i < 16; i++) assertEquals(50, partition.batch(i).size());
    }

    @Test void pinsVersionOneDigestLayout() throws Exception {
        // Length-prefixed UTF-8 version and kind, then big-endian int size/count and long numbers.
        byte[] version = "batch-partition-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] kind = "proposal".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] bytes = java.nio.ByteBuffer.allocate(4 + version.length + 4 + kind.length + 8 + 24)
            .putInt(version.length).put(version).putInt(kind.length).put(kind)
            .putInt(2).putInt(3).putLong(1).putLong(2).putLong(3).array();
        String expected = "45d6ba6d5c500c2c13672bbea765b5b0e15bcc3d86d77fb8f3107a4de4d70003";
        assertEquals(expected, HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertEquals(expected, new IntakeBatchPartition("proposal", List.of(3L, 1L, 2L),
            times(List.of(1L, 2L, 3L)), 2).snapshotDigest());
    }

    @Test void rejectsNullAndBlankArgumentsConsistently() {
        for (String kind : Arrays.asList(null, "", "   "))
            assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new IntakeBatchPartition(kind, List.of(), Map.of(), 2)).getMessage().contains("kind"));
        assertTrue(assertThrows(IllegalArgumentException.class,
            () -> new IntakeBatchPartition("proposal", null, Map.of(), 2)).getMessage().contains("numbers"));
        assertTrue(assertThrows(IllegalArgumentException.class,
            () -> new IntakeBatchPartition("proposal", List.of(), null, 2)).getMessage().contains("updated_at"));
        assertTrue(assertThrows(IllegalArgumentException.class,
            () -> new IntakeBatchPartition("proposal", Arrays.asList(1L, null), times(List.of(1L)), 2))
            .getMessage().contains("source number"));
    }

    @Test void partitions153IntoFourBatchesWithThreeInLast() {
        var partition = partition(153);
        assertEquals(4, partition.batchCount());
        assertEquals(List.of(151L, 152L, 153L), partition.batch(4));
        assertEquals(numbers(50), partition.batch(1));
    }

    @Test void timestampTiesUseNumberOrder() {
        var partition = new IntakeBatchPartition("issue", List.of(9L, 2L, 5L),
            Map.of(9L, Instant.EPOCH, 2L, Instant.EPOCH, 5L, Instant.EPOCH.minusSeconds(1)), 50);
        assertEquals(List.of(5L, 2L, 9L), partition.batch(1));
    }

    @Test void indexesShowValidRange() {
        for (int index : List.of(0, 17, -1)) {
            var error = assertThrows(IllegalArgumentException.class, () -> partition(754).batch(index));
            assertTrue(error.getMessage().contains("1..16"));
        }
    }

    @Test void sizesShowValidRange() {
        for (int size : List.of(-1, 0, 1001)) {
            var error = assertThrows(IllegalArgumentException.class,
                () -> new IntakeBatchPartition("issue", List.of(), Map.of(), size));
            assertTrue(error.getMessage().contains("1..1000"));
        }
        assertEquals(1, new IntakeBatchPartition("issue", List.of(1L), times(List.of(1L)), 1000).batchCount());
    }

    @Test void digestIsStableAndBindsOrderMembershipSizeAndKind() {
        var numbers = List.of(1L, 2L, 3L);
        var times = times(numbers);
        var original = new IntakeBatchPartition("issue", numbers, times, 50).snapshotDigest();
        assertTrue(original.matches("[0-9a-f]{64}"));
        assertEquals(original, new IntakeBatchPartition("issue", numbers, times, 50).snapshotDigest());
        var reordered = new HashMap<>(times);
        reordered.put(3L, Instant.EPOCH);
        assertNotEquals(original, new IntakeBatchPartition("issue", numbers, reordered, 50).snapshotDigest());
        assertNotEquals(original, new IntakeBatchPartition("issue", List.of(1L, 2L), times, 50).snapshotDigest());
        assertNotEquals(original, new IntakeBatchPartition("issue", numbers, times, 25).snapshotDigest());
        assertNotEquals(original, new IntakeBatchPartition("proposal", numbers, times, 50).snapshotDigest());
        var sameOrder = new HashMap<>(times);
        sameOrder.put(3L, Instant.EPOCH.plusSeconds(99));
        assertEquals(original, new IntakeBatchPartition("issue", numbers, sameOrder, 50).snapshotDigest());
    }

    @Test void emptyInventoryHasNoBatchesOrDefaultSelection() {
        var partition = partition(0);
        assertEquals(0, partition.batchCount());
        assertEquals(List.of(), partition.defaultSelection());
        for (int index : List.of(0, 1)) {
            var error = assertThrows(IllegalArgumentException.class, () -> partition.batch(index));
            assertTrue(error.getMessage().contains("no valid batch indexes"));
            assertTrue(error.getMessage().contains("0 batches"));
        }
        assertThrows(IllegalArgumentException.class, partition::oldestBatch);
        assertThrows(IllegalArgumentException.class, partition::newestBatch);
    }

    @Test void missingTimestampAndDuplicatesAreRejectedClearly() {
        var missing = assertThrows(IllegalArgumentException.class,
            () -> new IntakeBatchPartition("issue", List.of(7L), Map.of(), 50));
        assertTrue(missing.getMessage().contains("updated_at"));
        assertTrue(missing.getMessage().contains("7"));
        var duplicate = assertThrows(IllegalArgumentException.class,
            () -> new IntakeBatchPartition("issue", List.of(7L, 7L), times(List.of(7L)), 50));
        assertTrue(duplicate.getMessage().contains("duplicate"));
        assertTrue(duplicate.getMessage().contains("7"));
    }

    @Test void defaultSelectionChoosesOldestAndNewestWithoutDuplicates() {
        assertEquals(50, IntakeBatchPartition.DEFAULT_BATCH_SIZE);
        assertEquals(List.of(1, 16), partition(754).defaultSelection());
        assertEquals(List.of(1), partition(50).defaultSelection());
        assertEquals(List.of(1), partition(1).defaultSelection());
    }

    @Test void shuffledInputProducesIdenticalBatchesAndDigest() {
        var original = partition(153);
        var shuffled = new ArrayList<>(numbers(153));
        for (int seed = 0; seed < 10; seed++) {
            Collections.shuffle(shuffled, new Random(seed));
            var actual = new IntakeBatchPartition("proposal", shuffled, times(shuffled), 50);
            assertEquals(original.snapshotDigest(), actual.snapshotDigest());
            for (int index = 1; index <= original.batchCount(); index++)
                assertEquals(original.batch(index), actual.batch(index));
        }
    }

    @Test void partitionDoesNotRetainMutableInputsAndBatchesAreImmutable() {
        var numbers = new ArrayList<>(List.of(2L, 1L));
        var times = times(numbers);
        var partition = new IntakeBatchPartition("issue", numbers, times, 50);
        var digest = partition.snapshotDigest();
        numbers.clear();
        times.clear();
        assertEquals(List.of(1L, 2L), partition.batch(1));
        assertEquals(digest, partition.snapshotDigest());
        assertThrows(UnsupportedOperationException.class, () -> partition.batch(1).add(3L));
        assertThrows(UnsupportedOperationException.class, () -> partition.defaultSelection().add(2));
    }
}
