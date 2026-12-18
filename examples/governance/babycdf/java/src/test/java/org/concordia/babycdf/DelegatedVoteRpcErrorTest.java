// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DelegatedVoteRpcErrorTest {
    @Test void rejectionKeepsCodeRedactedDescriptionAndCommandIdWithoutResubmitting() throws Exception {
        var calls = new AtomicInteger();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new CommandServiceGrpc.CommandServiceImplBase() {
                    @Override public void submitAndWait(CommandServiceOuterClass.SubmitAndWaitRequest request,
                            io.grpc.stub.StreamObserver<CommandServiceOuterClass.SubmitAndWaitResponse> response) {
                        calls.incrementAndGet();
                        response.onError(Status.INVALID_ARGUMENT.withDescription(
                                "INVALID_TOKEN(8,0): The command is missing a user-id. Authorization: Bearer s3cr3t-token")
                                .asRuntimeException());
                    }
                }).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try (var rpc = new DelegatedVoteRpc(channel, "a".repeat(64), false)) {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
                    CommandsOuterClass.Commands.newBuilder().setCommandId("babycdf-historical-decision-v1-x").addActAs("cdf")).build();
            var failure = assertThrows(IOException.class, () -> rpc.submit(request));
            assertTrue(failure.getMessage().startsWith("delegated vote submission status=INVALID_ARGUMENT"), failure.getMessage());
            assertTrue(failure.getMessage().contains("command=babycdf-historical-decision-v1-x"), failure.getMessage());
            assertTrue(failure.getMessage().contains("missing a user-id"), failure.getMessage());
            assertFalse(failure.getMessage().contains("s3cr3t-token"), failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(1, calls.get(), "a rejected submission is never retried by the transport");
        } finally {
            server.shutdownNow();
        }
    }

    @Test void descriptionIsBoundedAndSecretsAreRedacted() {
        assertEquals("none", DelegatedVoteRpc.redactedDescription(null));
        assertEquals("token=<redacted> x", DelegatedVoteRpc.redactedDescription("token=ghp_abcdef x"));
        assertFalse(DelegatedVoteRpc.redactedDescription("jwt eyJhbGc.eyJzdWI.sig").contains("eyJ"));
        assertTrue(DelegatedVoteRpc.redactedDescription("x".repeat(2000)).length() <= 259);
    }

    @Test void credentialShapesAreRedacted() {
        for (String description : new String[]{
                "Authorization: Basic abc123",
                "authorization=Basic abc123 trailing words",
                "{\"token\":\"abc123\"}",
                "{\"access_token\": \"abc123\", \"ok\": 1}",
                "client_secret=abc123&grant=x",
                "api_key=abc123",
                "x-api-key: abc123",
                "basic abc123"}) {
            String redacted = DelegatedVoteRpc.redactedDescription(description);
            assertFalse(redacted.contains("abc123"), description + " -> " + redacted);
            assertTrue(redacted.contains("<redacted>"), redacted);
        }
        assertEquals("INVALID_TOKEN(8,0): The command is missing a user-id",
                DelegatedVoteRpc.redactedDescription("INVALID_TOKEN(8,0): The command is missing a user-id"));
    }
}
