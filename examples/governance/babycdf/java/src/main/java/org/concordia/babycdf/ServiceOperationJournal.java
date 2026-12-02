// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

final class ServiceOperationJournal {
    private final Path root;

    ServiceOperationJournal(Path root) { this.root = IntakeLedger.validateJournal(root); }

    static String resolveIdentity(String proposalCid, String governorCid, String opener) {
        return identity("resolve", proposalCid, governorCid, opener);
    }

    static String executeIdentity(String executableCid, String opener) {
        return identity("execute", executableCid, opener);
    }

    private static String identity(String operation, String... fields) {
        var canonical = new StringBuilder(operation).append("/v1");
        for (String field : fields) {
            if (field == null || field.isEmpty()) throw new IllegalArgumentException("operation identity required");
            canonical.append(':').append(field.length()).append(':').append(field);
        }
        return "babycdf-" + operation + "-v1-" + SourceObservation.hash(canonical.toString());
    }

    java.util.List<byte[]> intents(String operation) throws IOException {
        if (!java.util.Set.of("resolve", "execute").contains(operation)) throw new IOException("BLOCKED: unknown operation");
        var result = new java.util.ArrayList<byte[]>();
        try (var paths = Files.newDirectoryStream(root, "babycdf-" + operation + "-v1-*.intent")) {
            for (var path : paths) {
                if (result.size() >= 10000) throw new IOException("BLOCKED: service journal bound exceeded");
                String id = path.getFileName().toString().replaceFirst("[.]intent$", "");
                marker(id, "intent");
                result.add(IntakeLedger.readMarker(path));
            }
        }
        return java.util.List.copyOf(result);
    }

    boolean recordIntent(String commandId, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > 1_000_000)
            throw new IOException("BLOCKED: invalid service intent payload size");
        var path = marker(commandId, "intent");
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            same(path, payload);
            return false;
        }
        try { IntakeLedger.recordServiceOperationMarker(root, path.getFileName().toString(), payload); }
        catch (java.nio.file.FileAlreadyExistsException raced) {
            same(path, payload);
            return false;
        }
        return true;
    }

    void recordReceipt(String commandId, String proof) throws IOException {
        if (!Files.exists(marker(commandId, "intent"), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("BLOCKED: receipt without operation intent");
        if (proof == null || proof.isEmpty()) throw new IOException("BLOCKED: empty operation proof");
        var path = marker(commandId, "receipt");
        var payload = proof.getBytes(StandardCharsets.UTF_8);
        if (payload.length > 1_000_000) throw new IOException("BLOCKED: oversized service proof");
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { same(path, payload); return; }
        try { IntakeLedger.recordServiceOperationMarker(root, path.getFileName().toString(), payload); }
        catch (java.nio.file.FileAlreadyExistsException raced) { same(path, payload); }
    }

    private Path marker(String commandId, String kind) throws IOException {
        if (commandId == null || !commandId.matches("babycdf-(resolve|execute)-v1-[0-9a-f]{64}"))
            throw new IOException("BLOCKED: invalid service command identity");
        return root.resolve(commandId + "." + kind);
    }

    private static void same(Path path, byte[] payload) throws IOException {
        if (!Arrays.equals(IntakeLedger.readMarker(path), payload))
            throw new IOException("BLOCKED: service operation journal payload conflict");
    }
}
