// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IntakeGitHubGraphqlTest {
    @TempDir Path root;

    private IntakeGitHub github() throws IOException {
        var file = root.resolve("token");
        Files.writeString(file, "graphql-secret-token\n");
        return IntakeGitHub.configured(Map.of("INTAKE_GITHUB_TOKEN_FILE", file.toString()));
    }

    private static HttpResponse<InputStream> response(int status, byte[] body) {
        return new HttpResponse<>() {
            public int statusCode() { return status; }
            public HttpRequest request() { return null; }
            public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
            public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            public InputStream body() { return new ByteArrayInputStream(body); }
            public Optional<SSLSession> sslSession() { return Optional.empty(); }
            public URI uri() { return IntakeGitHub.GRAPHQL; }
            public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }

    @Test void postsToTheGraphqlEndpointWithTheCollectorCredential() throws Exception {
        var seen = new ArrayList<HttpRequest>();
        var transport = github().graphqlTransport(request -> { seen.add(request); return response(200, "{\"data\":{}}".getBytes()); });
        assertArrayEquals("{\"data\":{}}".getBytes(), transport.post("{}".getBytes()));
        var request = seen.getFirst();
        assertEquals(URI.create("https://api.github.com/graphql"), request.uri());
        assertEquals("POST", request.method());
        assertEquals(List.of("Bearer graphql-secret-token"), request.headers().allValues("Authorization"));
    }

    @Test void nonOkAndOversizedResponsesFailWithoutTheCredential() throws Exception {
        for (var failing : List.of(response(502, new byte[0]), response(200, new byte[2 * 1024 * 1024 + 1]))) {
            var transport = github().graphqlTransport(request -> failing);
            var failure = assertThrows(IOException.class, () -> transport.post("{}".getBytes()));
            assertFalse(String.valueOf(failure.getMessage()).contains("graphql-secret-token"));
            assertNull(failure.getCause());
        }
    }
}
