// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

public enum WorkerRole {
    CATALOGUER("cataloguer"),
    ROUND_OPENER("round-opener"),
    VOTE_IMPORTER("vote-importer"),
    HISTORICAL_ATTESTOR("historical-attestor"),
    RESOLVER("resolver"),
    EXECUTOR("executor"),
    REVIEWER("reviewer");

    private final String command;
    WorkerRole(String command) { this.command = command; }
    public String command() { return command; }
    public static WorkerRole parse(String command) {
        for (WorkerRole role : values()) if (role.command.equals(command)) return role;
        throw new IllegalArgumentException("BLOCKED: unknown worker role: " + command);
    }
}
