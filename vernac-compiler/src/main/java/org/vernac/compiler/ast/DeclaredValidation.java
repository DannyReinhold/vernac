// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.ast;

import java.util.List;

/** Explicit validation blocks on a declaration or on one of its operations. */
public record DeclaredValidation(ValidationRuleNode rule, String scope, MethodNode method) {
    public static boolean supports(String kind) {
        return switch (kind) {
            case "aggregate", "entity", "value_object", "enum", "event", "use_case",
                 "domain_service", "outbound_adapter" -> true;
            default -> false;
        };
    }

    public static List<DeclaredValidation> on(TopLevelDefinition definition) {
        return switch (definition) {
            case AggregateNode node -> onDeclaration(node.validations(), "state");
            case EntityNode node -> onDeclaration(node.validations(), "state");
            case ValueObjectNode node -> onDeclaration(node.validations(), "state");
            case EventNode node -> onDeclaration(node.validations(), "state");
            case UseCaseNode node -> onDeclaration(node.validations(), "input");
            case DomainServiceNode node -> onMethods(node.methods());
            case OutboundAdapterNode node -> onMethods(node.methods());
            default -> List.of();
        };
    }

    private static List<DeclaredValidation> onDeclaration(List<ValidationRuleNode> rules, String scope) {
        return rules.stream().map(rule -> new DeclaredValidation(rule, scope, null)).toList();
    }

    private static List<DeclaredValidation> onMethods(List<ServiceMethodNode> methods) {
        return methods.stream().flatMap(method -> method.validations().stream()
                .map(rule -> new DeclaredValidation(rule, "operation_input", method.method()))).toList();
    }
}
