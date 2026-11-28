// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.intellij;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.ui.Messages;
import com.intellij.testFramework.LightVirtualFile;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Runs saved sources using the same CLI distribution and workspace process as terminal clients. */
public final class VernacWarmTestAction extends AnAction {
    public VernacWarmTestAction() {
        super("Run Warm Tests", "Run a named scenario or affected scenarios on saved Vernac sources", null);
    }

    @Override public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override public void update(@NotNull AnActionEvent event) {
        var project = event.getProject();
        event.getPresentation().setEnabled(project != null && project.getBasePath() != null);
    }

    @Override public void actionPerformed(@NotNull AnActionEvent event) {
        var project = event.getProject();
        if (project == null || project.getBasePath() == null) return;
        var workspace = Path.of(project.getBasePath());
        String selected = Messages.showInputDialog(project,
                "Scenario ID such as app.Checks.counter. Leave empty to run affected scenarios.",
                "Run Warm Vernac Tests", Messages.getQuestionIcon());
        if (selected == null) return;
        List<String> command;
        try {
            command = command(workspace, selected.strip());
        } catch (IllegalArgumentException failure) {
            Messages.showErrorDialog(project, failure.getMessage(), "Run Warm Vernac Tests");
            return;
        }
        FileDocumentManager.getInstance().saveAllDocuments();
        new Task.Backgroundable(project, "Running Vernac tests", false) {
            @Override public void run(@NotNull ProgressIndicator indicator) {
                String report = execute(command, workspace);
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (project.isDisposed()) return;
                    var file = new LightVirtualFile("vernac-test-result.txt", report);
                    file.setWritable(false);
                    new OpenFileDescriptor(project, file).navigate(true);
                });
            }
        }.queue();
    }

    private static List<String> command(Path workspace, String scenario) {
        String installation = System.getenv("VERNAC_HOME");
        if (installation == null || installation.isBlank())
            throw new IllegalArgumentException("Set VERNAC_HOME to the extracted Vernac CLI directory.");
        Path library = Path.of(installation).toAbsolutePath().resolve("lib");
        if (!Files.isDirectory(library)) throw new IllegalArgumentException("Vernac CLI libraries are missing: " + library);
        String javaHome = System.getenv("JAVA_HOME");
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        String java = javaHome == null || javaHome.isBlank()
                ? executable : Path.of(javaHome, "bin", executable).toString();
        String classpath = library.resolve("*").toString();
        String extra = System.getenv("VERNAC_PROJECT_CLASSPATH");
        if (extra != null && !extra.isBlank()) classpath += File.pathSeparator + extra;
        var command = new ArrayList<>(List.of(java, "-cp", classpath, "org.vernac.compiler.pipeline.ScenarioCli",
                "test", "--warm", workspace.toString()));
        String profile = System.getenv("VERNAC_TEST_PROFILE");
        if (profile != null && !profile.isBlank()) {
            if (!Set.of("domain", "mvc", "postgres").contains(profile))
                throw new IllegalArgumentException("VERNAC_TEST_PROFILE must be domain, mvc or postgres.");
            command.add(profile);
        }
        if (!scenario.isEmpty()) command.addAll(List.of("--scenario", scenario));
        return command;
    }

    private static String execute(List<String> command, Path workspace) {
        Path output = null;
        Process process = null;
        try {
            output = Files.createTempFile("vernac-ide-test-", ".log");
            process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true)
                    .redirectOutput(output.toFile()).start();
            process.getOutputStream().close();
            if (!process.waitFor(75, TimeUnit.SECONDS)) return "The Vernac test client timed out.";
            return "Vernac exit code " + process.exitValue() + "\n\n" + Files.readString(output);
        } catch (IOException failure) {
            return failure.toString();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return "The Vernac test client was interrupted.";
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (output != null) {
                try { Files.deleteIfExists(output); }
                catch (IOException ignored) { output.toFile().deleteOnExit(); }
            }
        }
    }
}
