// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Each consumer owns its progress; an uncertain effect is reconciled, never blindly replayed. */
public final class CatalogueWorkerProgress implements AutoCloseable {
    public enum State { PENDING, IN_FLIGHT, COMPLETED, HELD, RETRY }
    public enum Proof { APPLIED, NOT_APPLIED, UNKNOWN }
    public interface Effects {
        Proof proof(CatalogueGenerationView.Source source) throws IOException;
        void apply(CatalogueGenerationView.Source source) throws IOException;
    }
    private final Path file;
    private final CatalogueCohortManifest.Manifest manifest;
    private final WorkerRole role;
    private final String integrityIdentity;
    private final List<CatalogueGenerationView.Source> members;
    private final List<State> states;
    private int cursor;
    private FileChannel ownerChannel;
    private java.nio.channels.FileLock ownerLock;
    private boolean closed;
    public CatalogueWorkerProgress(Path file, CatalogueCohortManifest.Manifest manifest, WorkerRole role)
            throws IOException {
        this.file = file;
        this.manifest = manifest;
        integrityIdentity = CatalogueCohortManifest.create(manifest.context(), manifest.cohort()).identity();
        if (!integrityIdentity.equals(manifest.identity())) throw new IOException("invalid progress cohort identity");
        this.role = Objects.requireNonNull(role);
        members = manifest.cohort().page(manifest.context().batchIndex(), manifest.context().batchSize());
        states = new ArrayList<>(Collections.nCopies(members.size(), State.PENDING));
        try {
            acquireOwner();
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) load();
            else persist();
        } catch (IOException | RuntimeException failure) {
            try { close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }
    private void acquireOwner() throws IOException {
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(parent)
                || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !parent.toRealPath().equals(parent))
            throw new IOException("invalid worker progress ownership path");
        Path sidecar = parent.resolve(file.getFileName().toString() + ".lock");
        if (Files.isSymbolicLink(sidecar)) throw new IOException("worker progress lock must not be a symlink");
        ownerChannel = FileChannel.open(sidecar, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        if (!Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("invalid worker progress lock");
        try { ownerLock = ownerChannel.tryLock(); }
        catch (java.nio.channels.OverlappingFileLockException busy) {
            throw new IOException("worker progress already owned", busy);
        }
        if (ownerLock == null) throw new IOException("worker progress already owned");
    }
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException failure = null;
        try { if (ownerLock != null) ownerLock.release(); }
        catch (IOException problem) { failure = problem; }
        try { if (ownerChannel != null) ownerChannel.close(); }
        catch (IOException problem) { if (failure == null) failure = problem; else failure.addSuppressed(problem); }
        if (failure != null) throw failure;
    }
    private String binding() { return "babycdf-worker-progress/v1\n" + manifest.identity() + "\n" + role.command() + "\n"; }
    private String payload() {
        StringBuilder text = new StringBuilder(binding()).append(cursor).append('\n');
        for (int i = 0; i < members.size(); i++)
            text.append(members.get(i).number()).append('|').append(states.get(i).name()).append('\n');
        return text.toString();
    }
    private void load() throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) > 65536) throw new IOException("invalid worker progress file");
        String raw = Files.readString(file);
        int split = raw.lastIndexOf("sha256=");
        if (split < 0) throw new IOException("worker progress checksum missing");
        String body = raw.substring(0, split);
        if (!raw.substring(split).equals("sha256=" + SourceObservation.hash(body) + "\n") || !body.startsWith(binding()))
            throw new IOException("worker progress binding/integrity mismatch");
        String[] lines = body.substring(binding().length()).split("\n");
        try {
            cursor = Integer.parseInt(lines[0]);
            if (cursor < 0 || cursor >= Math.max(1, members.size()) || lines.length != members.size() + 1)
                throw new IllegalArgumentException();
            for (int i = 0; i < members.size(); i++) {
                String[] row = lines[i + 1].split("\\|");
                if (row.length != 2 || Long.parseLong(row[0]) != members.get(i).number()) throw new IllegalArgumentException();
                states.set(i, State.valueOf(row[1]));
            }
        } catch (RuntimeException invalid) { throw new IOException("invalid worker progress", invalid); }
    }
    private void persist() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("invalid worker progress path");
        String body = payload();
        Path next = Files.createTempFile(parent, "worker-progress-", ".pending");
        try (var output = FileChannel.open(next, StandardOpenOption.WRITE)) {
            var bytes = java.nio.charset.StandardCharsets.UTF_8.encode(body + "sha256=" + SourceObservation.hash(body) + "\n");
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) { directory.force(true); }
    }
    public synchronized List<State> states() { return List.copyOf(states); }
    public synchronized int run(int budget, CatalogueCohortManifest.SourceVerifier current, Effects effects)
            throws IOException {
        if (closed) throw new IOException("worker progress owner is closed");
        if (budget < 1 || budget > 50) throw new IllegalArgumentException("worker budget must be 1..50");
        int visited = 0;
        int limit = Math.min(budget, members.size());
        while (visited < limit) {
            int index = cursor;
            var source = members.get(index);
            State state = states.get(index);
            if (state != State.COMPLETED) {
                if (state == State.IN_FLIGHT) {
                    Proof proof = effects.proof(source);
                    if (proof == Proof.APPLIED) states.set(index, State.COMPLETED);
                    else if (proof == Proof.NOT_APPLIED) states.set(index, State.RETRY);
                } else if (!current.current(source)) states.set(index, State.HELD);
                else {
                    states.set(index, State.IN_FLIGHT);
                    persist();
                    effects.apply(source);
                    if (effects.proof(source) == Proof.APPLIED) states.set(index, State.COMPLETED);
                }
            }
            cursor = (cursor + 1) % members.size();
            persist();
            visited++;
        }
        return visited;
    }
}
