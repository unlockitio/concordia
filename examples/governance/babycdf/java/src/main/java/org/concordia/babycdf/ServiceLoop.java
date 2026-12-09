// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;

final class ServiceLoop {
    @FunctionalInterface interface Cycle { int step() throws IOException; }
    private ServiceLoop() {}
    static void run(int attempts, long intervalMillis, Cycle cycle) throws IOException, InterruptedException {
        if (attempts < 1 || attempts > 86400 || intervalMillis < 1 || intervalMillis > 60000)
            throw new IllegalArgumentException("BLOCKED: bounded service loop required");
        for (int attempt = 0; attempt < attempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("service stopping");
            try { cycle.step(); }
            catch (IOException blocked) { System.err.println(blocked.getMessage()); }
            if (attempt + 1 < attempts) Thread.sleep(intervalMillis);
        }
    }
}
