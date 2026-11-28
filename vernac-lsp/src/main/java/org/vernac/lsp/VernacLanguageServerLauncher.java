// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0

package org.vernac.lsp;

import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.services.LanguageClient;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

public class VernacLanguageServerLauncher {

    public static void main(String[] args) throws ExecutionException, InterruptedException {
        startServer(System.in, System.out);
    }

    public static void startServer(InputStream in, OutputStream out) throws ExecutionException, InterruptedException {
        startSession(in, out, () -> System.exit(0));
    }

    public static void startSession(InputStream in, OutputStream out, Runnable detach)
            throws ExecutionException, InterruptedException {
        var server = new VernacLanguageServer(detach);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var launcher = new Launcher.Builder<LanguageClient>()
                    .setLocalService(server).setRemoteInterface(LanguageClient.class)
                    .setInput(in).setOutput(out).setExecutorService(executor).create();
            server.connect(launcher.getRemoteProxy());
            launcher.startListening().get();
        }
    }
}
