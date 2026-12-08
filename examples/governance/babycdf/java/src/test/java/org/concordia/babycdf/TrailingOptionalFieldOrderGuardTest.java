// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the Daml declared field order for every Optional field whose Java read is TOLERATED.
 *
 * <p>Tolerating an absent label is only sound while the field is DECLARED LAST, because the Ledger
 * API elides a trailing None and nothing else. If someone adds a field after one of these, the
 * elision stops happening, an absent label stops meaning None, and the tolerant read would silently
 * accept a genuinely malformed record. This test fails in that case.
 *
 * <p>Design choice: a single explicit table checked against the real .daml sources, rather than
 * deriving the list from the Java code. The table is the reviewable statement of intent ("these and
 * only these reads are allowed to tolerate absence"), and checking it against the sources catches
 * BOTH a Daml reorder and an undeclared new tolerant read. Deriving the list from Java could only
 * ever confirm what the code already does, which proves nothing about intent.
 */
class TrailingOptionalFieldOrderGuardTest {

    /** A field whose Java read tolerates an absent label: it MUST be declared last. */
    private record Tolerated(String file, String declaration, String field) {}

    /** A field whose Java read stays STRICT because it is NOT last: it must NOT become last. */
    private record Strict(String file, String declaration, String field) {}

    /**
     * A declaration whose LAST fields are all Optional. The Ledger API elides ALL of them when
     * they are all None, so every one must be read through the shared tolerant mechanism.
     */
    private record OptionalSuffix(String file, String declaration, List<String> trailingFields) {}

    /** One declared field: its name and its declared type text, from ONE declaration only. */
    private record Field(String name, String type) {
        boolean isOptional() { return type.startsWith("Optional "); }
    }

    private static final List<Tolerated> TOLERATED = List.of(
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/SourceObservationCredential.daml",
                    "SourceObservationCredential", "previousDigest"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/DelegatedVote.daml",
                    "GithubVoteEvidence", "sha"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/RuleVote.daml",
                    "AgendaExecution", "outcome"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/RuleVote.daml",
                    "AgendaAction", "sourceSnapshot"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml",
                    "SourceAgendaSnapshot", "previousRound"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml",
                    "SourceAgendaRequest", "previousRound"),
            new Tolerated("impl/daml/Cap/Examples/BabyCdf/Rights.daml",
                    "RegisteredVotingRight", "registrationExpiresAt"));

    /**
     * Declarations whose trailing run of Optional fields is longer than one. ALL of them are
     * elided together when all are None, so each must be read tolerantly.
     *
     * <p>{@code Snapshot} is the real case and the reason this category exists: the rules check
     * REQUIRES {@code cid == None}, so on a real rules execution both trailing optionals are
     * absent from the wire. It is declared in the imported cap-core package; the path used here is
     * that package's TRACKED SOURCE, not a generated {@code .daml/dependencies} copy, which is
     * gitignored and may be absent.
     */
    private static final List<OptionalSuffix> OPTIONAL_SUFFIXES = List.of(
            new OptionalSuffix("../../../cap-core/types/daml/Cap/Core/Types.daml",
                    "Snapshot", List.of("state", "cid")));

    private static final List<Strict> STRICT = List.of(
            new Strict("impl/daml/Cap/Examples/BabyCdf/RuleVote.daml",
                    "AgendaExecution", "sourceSnapshot"),
            new Strict("impl/daml/Cap/Examples/BabyCdf/RuleVote.daml",
                    "AgendaProposal", "sourceSnapshot"),
            new Strict("impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml",
                    "SourceAgendaSnapshot", "previousDigest"),
            new Strict("impl/daml/Cap/Examples/BabyCdf/SourceObservationCredential.daml",
                    "Observation", "parentPR"));

    /** babycdf root, resolved from the surefire working directory (the java module). */
    private static Path babycdf() {
        for (Path candidate : List.of(Path.of(".."), Path.of("."), Path.of("../.."))) {
            if (Files.isDirectory(candidate.resolve("impl/daml/Cap/Examples/BabyCdf"))) return candidate;
        }
        throw new AssertionError("cannot locate the babycdf package root from " + Path.of(".").toAbsolutePath());
    }

    /**
     * Declared fields of ONE Daml template or data declaration, in order, each with its declared
     * TYPE. Parsing is scoped strictly to the selected declaration body, so a field of the same
     * name in a different declaration in the same file cannot satisfy or mask an assertion.
     * Accepts both one-field-per-line and semicolon-separated styles, and stops at the
     * `where`/`deriving` terminator or at the next top-level declaration.
     */
    private static List<Field> declaredFields(Path file, String declaration) throws IOException {
        var lines = Files.readAllLines(file);
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).strip();
            if (trimmed.matches("^(template|data)\\s+" + declaration + "\\b.*")) { start = i; break; }
        }
        assertTrue(start >= 0, "declaration not found: " + declaration + " in " + file);
        var fields = new ArrayList<Field>();
        boolean inBody = false;
        for (int i = start; i < lines.size(); i++) {
            String raw = lines.get(i);
            String trimmed = raw.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) continue;
            // A non-indented line after the header ends this declaration: scope stays local.
            if (i > start && raw.length() > 0 && !Character.isWhitespace(raw.charAt(0))) break;
            if (trimmed.startsWith("where") || trimmed.startsWith("deriving")) break;
            String body = trimmed;
            if (!inBody) {
                int withAt = body.indexOf("with");
                if (withAt < 0) continue;
                inBody = true;
                body = body.substring(withAt + 4);
            }
            for (String part : body.split(";")) {
                String piece = part.strip();
                if (piece.isEmpty()) continue;
                int colon = piece.indexOf(':');
                if (colon <= 0) continue;
                String name = piece.substring(0, colon).strip();
                String type = piece.substring(colon + 1).strip();
                if (name.matches("[a-z][A-Za-z0-9_']*") && !type.isEmpty()) fields.add(new Field(name, type));
            }
        }
        assertFalse(fields.isEmpty(), "no fields parsed for " + declaration + " in " + file);
        return fields;
    }

    private static List<String> names(List<Field> fields) {
        return fields.stream().map(Field::name).toList();
    }

    private static Field field(List<Field> fields, String name) {
        return fields.stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
    }

    @Test void parserRecoversAKnownFieldOrderAndTypes() throws Exception {
        // Self-check: if the parser silently broke, every other assertion here would be vacuous.
        var fields = declaredFields(babycdf().resolve(
                "impl/daml/Cap/Examples/BabyCdf/SourceObservationCredential.daml"), "SourceObservationCredential");
        assertEquals(List.of("opener", "repo", "observation", "fingerprint", "version", "previousDigest"),
                names(fields), "the parser no longer recovers the known SourceObservationCredential order");
        assertEquals("Optional Text", field(fields, "previousDigest").type(),
                "the parser must recover the declared TYPE, not just the name");
        assertEquals("Party", field(fields, "opener").type());
    }

    /**
     * The parser must read the SELECTED declaration only. `Observation` and `SourceAgendaSnapshot`
     * both declare a field named `observation`/`fingerprint`, and several declarations in RuleVote
     * share field names, so a whole-file search could satisfy an assertion from the wrong
     * declaration. This proves the scoping, including that the TYPE comes from the right one.
     */
    @Test void parserIsScopedToTheSelectedDeclarationWhenNamesCollide() throws Exception {
        var root = babycdf();
        var credentialFile = root.resolve("impl/daml/Cap/Examples/BabyCdf/SourceObservationCredential.daml");
        // `fingerprint` exists in SourceObservationCredential (Text) and in SourceAgendaSnapshot.
        var credential = declaredFields(credentialFile, "SourceObservationCredential");
        var observation = declaredFields(credentialFile, "Observation");
        // Same file, two declarations: the field sets must differ, proving we did not read the file.
        assertNotEquals(names(credential), names(observation));
        assertNull(field(credential, "parentPR"), "parentPR belongs to Observation, not the credential");
        assertNull(field(observation, "previousDigest"), "previousDigest belongs to the credential, not Observation");
        // A name present in BOTH must resolve to each declaration's own type and position.
        var snapshotFile = root.resolve("impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml");
        var snapshot = declaredFields(snapshotFile, "SourceAgendaSnapshot");
        var request = declaredFields(snapshotFile, "SourceAgendaRequest");
        assertEquals("Optional Text", field(snapshot, "previousRound").type());
        assertEquals("Optional Text", field(request, "previousRound").type());
        // previousRound is last in BOTH, but at different positions, which only per-declaration
        // parsing can establish.
        assertEquals(names(snapshot).size() - 1, names(snapshot).indexOf("previousRound"));
        assertEquals(names(request).size() - 1, names(request).indexOf("previousRound"));
        assertNotEquals(names(snapshot).size(), names(request).size());
    }

    @Test void everyToleratedOptionalIsStillDeclaredLast() throws Exception {
        var root = babycdf();
        var failures = new ArrayList<String>();
        for (var entry : TOLERATED) {
            var fields = declaredFields(root.resolve(entry.file()), entry.declaration());
            int index = names(fields).indexOf(entry.field());
            if (index < 0) { failures.add(entry.declaration() + "." + entry.field() + " no longer exists"); continue; }
            if (index != fields.size() - 1)
                failures.add(entry.declaration() + "." + entry.field() + " is now field "
                        + (index + 1) + " of " + fields.size() + " (declared order: " + names(fields) + "). "
                        + "A tolerated absent label is only None while the field is LAST.");
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test void everyStrictOptionalIsStillNotDeclaredLast() throws Exception {
        var root = babycdf();
        var failures = new ArrayList<String>();
        for (var entry : STRICT) {
            var fields = declaredFields(root.resolve(entry.file()), entry.declaration());
            int index = names(fields).indexOf(entry.field());
            if (index < 0) { failures.add(entry.declaration() + "." + entry.field() + " no longer exists"); continue; }
            if (index == fields.size() - 1)
                failures.add(entry.declaration() + "." + entry.field() + " became the LAST field of "
                        + fields.size() + ", so it can now be elided and its strict read must be revisited.");
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    /**
     * Every tolerated field must really be Optional, read from ITS OWN declaration. A whole-file
     * regex would pass if any declaration in the file happened to declare that name as Optional.
     */
    @Test void everyToleratedFieldIsDeclaredOptionalInItsOwnDeclaration() throws Exception {
        var root = babycdf();
        for (var entry : TOLERATED) {
            var fields = declaredFields(root.resolve(entry.file()), entry.declaration());
            var found = field(fields, entry.field());
            assertNotNull(found, entry.declaration() + "." + entry.field() + " no longer exists");
            assertTrue(found.isOptional(), entry.declaration() + "." + entry.field()
                    + " is declared as '" + found.type() + "', not Optional, so tolerating an absent"
                    + " label would accept a malformed record");
        }
    }

    /**
     * For a declaration ending in a RUN of Optional fields, every field in that run is elidable,
     * so the whole suffix must be Optional and must still sit at the end.
     */
    @Test void everyOptionalSuffixIsStillEntirelyOptionalAndTrailing() throws Exception {
        var root = babycdf();
        for (var entry : OPTIONAL_SUFFIXES) {
            var fields = declaredFields(root.resolve(entry.file()), entry.declaration());
            var expected = entry.trailingFields();
            var actual = names(fields).subList(Math.max(0, fields.size() - expected.size()), fields.size());
            assertEquals(expected, actual, entry.declaration()
                    + " no longer ends in the expected Optional run; all of them are elided together");
            for (String name : expected) {
                var found = field(fields, name);
                assertNotNull(found, entry.declaration() + "." + name + " no longer exists");
                assertTrue(found.isOptional(), entry.declaration() + "." + name
                        + " is declared as '" + found.type() + "', not Optional");
            }
        }
    }

    /**
     * Sites that must keep the STRICT reader even though the field is trailing, because their own
     * precondition makes `Some` mandatory. Pinned statically because no offline fixture can reach
     * them: the catalogue `Server` double hardcodes version=1 with an empty previousDigest, so it
     * can never produce the version-2 revision that `attest`'s `old != null` branch requires.
     * Without this guard, relaxing that read is a silent fail-open change that no test observes.
     */
    @Test void sitesThatMustStayStrictStillUseTheStrictReader() throws Exception {
        var file = babycdf().resolve("java/src/main/java/org/concordia/babycdf/SourceCatalogueLedger.java");
        var lines = Files.readAllLines(file);
        var reads = new ArrayList<String>();
        for (String line : lines)
            if (line.contains("\"previousDigest\"")) reads.add(line.strip());
        assertEquals(1, reads.size(), "expected exactly one previousDigest read in attest, found: " + reads);
        String read = reads.getFirst();
        assertTrue(read.contains("IntakeLedger.field("),
                "attest reads previousDigest only when old != null, so the credential is version >= 2 and the "
                        + "ensure clause REQUIRES Some. This read must stay strict and fail closed; found: " + read);
        assertFalse(read.contains("optionalField"),
                "tolerating an absent predecessor here would accept a revision with no predecessor: " + read);
    }

    /** The shared mechanism must be the only tolerant reader, so strictness cannot drift. */
    @Test void toleratedReadsGoThroughTheSharedMechanism() throws Exception {
        var main = babycdf().resolve("java/src/main/java/org/concordia/babycdf");
        try (Stream<Path> files = Files.list(main)) {
            var offenders = new ArrayList<String>();
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String name = file.getFileName().toString();
                // IntakeLedger declares the mechanism; ServiceLedgerValues re-exposes it.
                if (name.equals("IntakeLedger.java") || name.equals("ServiceLedgerValues.java")) continue;
                for (String line : Files.readAllLines(file)) {
                    // A hand-rolled "absent means None" is exactly the drift this guard prevents.
                    if (line.contains("getFieldsList().stream()") && line.contains("getLabel()")
                            && (line.contains("findFirst") || line.contains("orElse")))
                        offenders.add(name + ": " + line.strip());
                }
            }
            assertTrue(offenders.isEmpty(),
                    "hand-rolled tolerant Optional reads must use IntakeLedger.optionalField:\n"
                            + String.join("\n", offenders));
        }
    }
}
