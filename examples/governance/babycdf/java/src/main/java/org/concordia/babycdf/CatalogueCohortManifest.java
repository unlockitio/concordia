// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Immutable local batch membership. It does not keep archived ledger contracts active. */
public final class CatalogueCohortManifest {
    private static final String MAGIC = "babycdf-catalogue-cohort/v1";
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    public record Context(String repository, String governor, String owner, String demoPackage,
                          String implementationPackage, String batchKind, int batchIndex,
                          int batchSize, String filterScope) {
        public Context {
            for (String value : List.of(repository, governor, owner, demoPackage,
                    implementationPackage, batchKind, filterScope))
                if (value.isBlank()) throw new IllegalArgumentException("manifest context must be explicit");
            if (batchIndex < 0 || batchSize < 1 || batchSize > 50)
                throw new IllegalArgumentException("invalid batch bounds");
            if (!demoPackage.matches("[0-9a-f]{64}") || !implementationPackage.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("manifest requires exact package pins");
        }
    }
    public record Manifest(Context context, CatalogueGenerationView.Cohort cohort, String identity) { }
    @FunctionalInterface public interface SourceVerifier {
        boolean current(CatalogueGenerationView.Source source) throws IOException;
    }
    private CatalogueCohortManifest() { }

    public static Manifest create(Context context, CatalogueGenerationView.Cohort cohort) throws IOException {
        return new Manifest(context, cohort, digest(payload(context, cohort)));
    }
    /** A stale member is held, never replaced with a new observation under the old identity. */
    public static List<CatalogueGenerationView.Source> held(Manifest manifest, SourceVerifier verifier)
            throws IOException {
        validate(manifest);
        var held = new ArrayList<CatalogueGenerationView.Source>();
        for (var source : manifest.cohort().page(manifest.context().batchIndex(), manifest.context().batchSize()))
            if (!verifier.current(source)) held.add(source);
        return List.copyOf(held);
    }
    public static void persist(Path target, Manifest manifest) throws IOException {
        validate(manifest);
        Path parent = target.toAbsolutePath().getParent();
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent))
            throw new IOException("manifest directory must already exist and not be a symlink");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!read(target, manifest.context()).equals(manifest))
                throw new IOException("immutable cohort already exists; choose an explicit new batch");
            return;
        }
        byte[] body = payload(manifest.context(), manifest.cohort());
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeUTF(MAGIC);
            output.writeUTF(manifest.identity());
            output.writeInt(body.length);
            output.write(body);
        }
        Path pending = Files.createTempFile(parent, "catalogue-cohort-", ".pending");
        try (var output = FileChannel.open(pending, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
            while (buffer.hasRemaining()) output.write(buffer);
            output.force(true);
        }
        try {
            Files.createLink(target, pending);
        } catch (FileAlreadyExistsException race) {
            if (!read(target, manifest.context()).equals(manifest))
                throw new IOException("concurrent immutable cohort differs", race);
        }
        Files.delete(pending);
        try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) { directory.force(true); }
    }
    public static Manifest read(Path target, Context expected) throws IOException {
        if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || Files.size(target) > MAX_BYTES)
            throw new IOException("unusable cohort manifest; existing state was not reset");
        try (var input = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(target)))) {
            if (!MAGIC.equals(input.readUTF())) throw new IOException("unknown cohort manifest schema");
            String identity = input.readUTF();
            int length = input.readInt();
            if (length < 0 || length > MAX_BYTES || length != input.available())
                throw new IOException("invalid cohort manifest length");
            byte[] body = input.readNBytes(length);
            if (!digest(body).equals(identity)) throw new IOException("cohort manifest integrity mismatch");
            try (var data = new DataInputStream(new ByteArrayInputStream(body))) {
                var context = new Context(data.readUTF(), data.readUTF(), data.readUTF(), data.readUTF(),
                        data.readUTF(), data.readUTF(), data.readInt(), data.readInt(), data.readUTF());
                if (!context.equals(expected)) throw new IOException("cohort manifest context mismatch");
                var checkpoint = new CatalogueGenerationView.Checkpoint(data.readUTF(), data.readLong(),
                        data.readUTF(), data.readBoolean(), data.readBoolean());
                int count = data.readInt();
                if (count < 0 || count > MAX_BYTES / 80) throw new IOException("invalid cohort member count");
                var sources = new ArrayList<CatalogueGenerationView.Source>();
                for (int i = 0; i < count; i++)
                    sources.add(new CatalogueGenerationView.Source(data.readLong(), data.readUTF(), data.readUTF()));
                if (data.available() != 0) throw new IOException("trailing cohort manifest data");
                var result = new Manifest(context, new CatalogueGenerationView.Cohort(checkpoint, sources), identity);
                validate(result);
                return result;
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid cohort manifest", invalid);
        }
    }
    private static void validate(Manifest manifest) throws IOException {
        if (!digest(payload(manifest.context(), manifest.cohort())).equals(manifest.identity()))
            throw new IOException("cohort identity mismatch");
    }
    private static byte[] payload(Context context, CatalogueGenerationView.Cohort cohort) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeUTF(context.repository()); out.writeUTF(context.governor()); out.writeUTF(context.owner());
            out.writeUTF(context.demoPackage()); out.writeUTF(context.implementationPackage());
            out.writeUTF(context.batchKind()); out.writeInt(context.batchIndex()); out.writeInt(context.batchSize());
            out.writeUTF(context.filterScope());
            var checkpoint = cohort.checkpoint();
            out.writeUTF(checkpoint.cid()); out.writeLong(checkpoint.generation()); out.writeUTF(checkpoint.fingerprint());
            out.writeBoolean(checkpoint.inProgress()); out.writeBoolean(checkpoint.completedFull());
            out.writeInt(cohort.sources().size());
            for (var source : cohort.sources()) {
                out.writeLong(source.number()); out.writeUTF(source.contractId()); out.writeUTF(source.fingerprint());
            }
        }
        if (bytes.size() > MAX_BYTES - 256) throw new IOException("cohort manifest exceeds local size budget");
        return bytes.toByteArray();
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
