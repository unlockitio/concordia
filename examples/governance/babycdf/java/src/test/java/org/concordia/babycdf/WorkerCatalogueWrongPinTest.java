// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCatalogueWrongPinTest {
    @TempDir Path path;
    @Test void implementationPackageCannotBeUsedForCheckpointCommand() throws Exception {
        String demo="a".repeat(64),impl="b".repeat(64);
        var server=new SourceCatalogueLedgerTest.Server();
        var factory=new WorkerRoleFactory(WorkerRole.CATALOGUER,"opener",Set.of(),Set.of(demo,impl));
        try(var ledger=factory.catalogue("opener",demo,impl,"user",path,server)) {
            var command=CommandsOuterClass.Commands.newBuilder().addActAs("opener").addCommands(
                CommandsOuterClass.Command.newBuilder().setCreate(CommandsOuterClass.CreateCommand.newBuilder()
                    .setTemplateId(IntakeLedger.id(impl,"Cap.Examples.BabyCdf.SourceCatalogue","SourceCheckpoint")))).build();
            var request=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.newBuilder().setCommands(command).build();
            assertThrows(IOException.class,()->ledger.submitScoped(request));
            assertEquals(0,server.sends);
        }
    }
}
