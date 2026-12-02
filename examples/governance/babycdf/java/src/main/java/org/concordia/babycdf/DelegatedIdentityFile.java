// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

/**
 * Explicit file-backed delegated identity configuration, following the existing credential
 * provisioning convention: an absolute path supplied by environment, never an ambient default and
 * never a hardcoded party or contract ID.
 *
 * <p>The file contents are configuration, not a secret, but no file content is ever logged.
 */
public final class DelegatedIdentityFile {
    static final String PATH = "INTAKE_DELEGATED_IDENTITY_FILE";
    static final String GOVERNOR = "INTAKE_GOVERNOR_CID";
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private DelegatedIdentityFile() {}

    /**
     * Loads the seven-party mapping and the externally configured governor pin. Fails closed on a
     * missing path, a missing governor pin, or any malformed, duplicate or incomplete mapping.
     */
    public static DelegatedIdentityConfig configured(Map<String, String> environment) throws IOException {
        String path = environment.get(PATH);
        if (path == null || path.isBlank())
            throw new IOException("explicit " + PATH + " required; no ambient identity configuration is used");
        String governor = environment.get(GOVERNOR);
        if (governor == null || governor.isBlank())
            throw new IOException("explicit " + GOVERNOR + " required; the governor pin is never inferred");
        return new DelegatedIdentityConfig(identities(read(Path.of(path))), governor);
    }

    private static JsonNode read(Path file) throws IOException {
        if (!file.isAbsolute()) throw new IOException("delegated identity file path must be absolute");
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("delegated identity file must be a regular non-symlink file");
        if (Files.size(file) > 65536) throw new IOException("delegated identity file exceeds bound");
        try { return JSON.readTree(Files.readAllBytes(file)); }
        catch (com.fasterxml.jackson.core.JacksonException malformed) {
            // Never echo file content in a diagnostic.
            throw new IOException("delegated identity file is not valid JSON");
        }
    }

    static java.util.List<DelegatedIdentityConfig.Identity> identities(JsonNode document) throws IOException {
        var rows = document != null && document.isObject() ? document.path("identities") : document;
        if (rows == null || !rows.isArray()) throw new IOException("delegated identity file requires an identities array");
        var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (var row : rows) {
            var party = row.path("party");
            var handle = row.path("handle");
            if (!party.isTextual() || !handle.isTextual())
                throw new IOException("each delegated identity requires a textual party and GitHub handle");
            identities.add(new DelegatedIdentityConfig.Identity(party.asText(), handle.asText()));
        }
        // DelegatedIdentityConfig enforces exactly seven distinct parties and handles.
        return identities;
    }
}
