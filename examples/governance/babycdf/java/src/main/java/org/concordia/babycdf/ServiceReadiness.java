// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

final class ServiceReadiness {
    private final Path marker;
    private final String binding;

    ServiceReadiness(Path journal, String binding) {
        marker = IntakeLedger.validateJournal(journal).resolve("first-cycle-v1.ready");
        this.binding = binding + "\n";
    }

    void reset() throws IOException {
        if (Files.isSymbolicLink(marker)) throw new IOException("BLOCKED: symlink readiness marker");
        Files.deleteIfExists(marker);
    }

    int cycle(ServiceLoop.Cycle cycle) throws IOException {
        int result = cycle.step();
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) complete();
        return result;
    }

    void complete() throws IOException {
        Path next = Files.createTempFile(marker.getParent(), "first-cycle-", ".pending");
        try (var output = FileChannel.open(next, StandardOpenOption.WRITE)) {
            var bytes = ByteBuffer.wrap(binding.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
        Files.move(next, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = FileChannel.open(marker.getParent(), StandardOpenOption.READ)) { directory.force(true); }
    }

    void requireCompleted() throws IOException {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 4096
                || !Files.readString(marker).equals(binding))
            throw new IOException("BLOCKED: first-cycle readiness unavailable or stale");
    }
}
