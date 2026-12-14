// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

record RoundConsumerConfiguration(int port, String owner, String implementationPackage,
        String demoPackage, String governor, String user, Path journal, boolean watch) {
    static RoundConsumerConfiguration parse(String[] args) throws IOException {
        if (args.length != 9 || !args[0].equals("--rounds")
                || !Set.of("run-once", "watch").contains(args[8]))
            throw new IOException("BLOCKED: consumer requires --rounds port owner impl demo governor user journal run-once|watch; operator cohorts are retired");
        int port;
        try { port = Integer.parseInt(args[1]); }
        catch (NumberFormatException invalid) { throw new IOException("BLOCKED: invalid consumer port", invalid); }
        if (port < 1 || port > 65535 || args[2].isBlank() || args[5].isBlank() || args[6].isBlank()
                || !args[3].matches("[0-9a-f]{64}") || !args[4].matches("[0-9a-f]{64}"))
            throw new IOException("BLOCKED: explicit consumer connection identities and package pins required");
        return new RoundConsumerConfiguration(port, args[2], args[3], args[4], args[5], args[6],
                IntakeLedger.validateJournal(Path.of(args[7])), args[8].equals("watch"));
    }

    WorkerRoleFactory factory(WorkerRole role) {
        if (role != WorkerRole.VOTE_IMPORTER && role != WorkerRole.HISTORICAL_ATTESTOR)
            throw new IllegalArgumentException("consumer role required");
        return new WorkerRoleFactory(role, owner, Set.of(),
                Set.copyOf(java.util.List.of(implementationPackage, demoPackage)));
    }
}
