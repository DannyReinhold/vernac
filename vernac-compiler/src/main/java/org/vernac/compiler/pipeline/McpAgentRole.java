// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import java.nio.file.Path;
import java.util.List;

/** Harness-selected permissions for a single MCP connection. */
enum McpAgentRole {
    FULL("full", true, true),
    CODER("coder", true, false),
    TESTER("tester", false, true),
    REVIEWER("reviewer", false, false);

    private static final Path MAIN = Path.of("src/main/vernac");
    private static final Path TESTS = Path.of("src/test/vernac");

    private final String option;
    private final boolean main;
    private final boolean tests;

    McpAgentRole(String option, boolean main, boolean tests) {
        this.option = option;
        this.main = main;
        this.tests = tests;
    }

    static McpAgentRole parse(String argument) {
        for (var role : values()) if (role.option.equals(argument)) return role;
        throw new IllegalArgumentException("Unknown MCP agent role. Use full, coder, tester or reviewer.");
    }

    boolean allows(String tool) {
        return switch (tool) {
            case "previewAddValueField", "previewCreateAggregate" -> main;
            case "apply", "applyChecked" -> main || tests;
            default -> true;
        };
    }

    String instructions() {
        return "MCP agent role: " + option + ". Workspace edit roots: "
                + (main && tests ? MAIN + ", " + TESTS : main ? MAIN : tests ? TESTS : "none") + ".";
    }

    String denial(String tool) {
        return "MCP agent role '" + option + "' cannot call " + tool + ". " + instructions();
    }

    String deniedEdit(Path workspace, List<VersionedSources.Edit> edits) {
        if (this == FULL) return null;
        Path root = workspace.toAbsolutePath().normalize();
        for (var edit : edits) {
            var paths = switch (edit) {
                case VersionedSources.Put put -> List.of(put.path());
                case VersionedSources.Delete delete -> List.of(delete.path());
                case VersionedSources.Move move -> List.of(move.from(), move.to());
            };
            for (Path path : paths) {
                Path target = root.resolve(path).normalize();
                if (main && target.startsWith(root.resolve(MAIN)) || tests && target.startsWith(root.resolve(TESTS)))
                    continue;
                String location = target.startsWith(root) ? root.relativize(target).toString() : "outside the workspace";
                return "MCP agent role '" + option + "' cannot edit " + location + ". " + instructions();
            }
        }
        return null;
    }
}
