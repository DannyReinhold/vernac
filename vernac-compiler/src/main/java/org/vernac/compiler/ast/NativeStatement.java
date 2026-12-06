// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.ast;

import java.util.List;
import java.util.Optional;

public sealed interface NativeStatement {
    default SourceLocation location() {
        return switch (this) {
            case Let let -> let.name().location();
            case Require rule -> rule.predicate().location();
            case Assign assignment -> assignment.location();
            case Send send -> send.expression().location();
            case Branch branch -> branch.location();
            case SetLocal assignment -> assignment.target().location();
            case While loop -> loop.location();
            case ForEach loop -> loop.location();
            case Return result -> result.location();
        };
    }

    record Let(KeywordExpression.Name name, KeywordExpression value, boolean mutable) implements NativeStatement { }
    record SetLocal(KeywordExpression.Name target, KeywordExpression value) implements NativeStatement { }
    record While(SourceLocation location, KeywordExpression condition, List<NativeStatement> body) implements NativeStatement {
        public While { body = List.copyOf(body); }
    }
    record ForEach(SourceLocation location, KeywordExpression.Name element, KeywordExpression collection,
                   List<NativeStatement> body) implements NativeStatement {
        public ForEach { body = List.copyOf(body); }
    }
    record Require(SourceLocation source, KeywordExpression predicate, String condition, String rejection)
            implements NativeStatement { }
    record Assign(SourceLocation location, String field, Optional<KeywordExpression> value) implements NativeStatement { }
    record Send(KeywordExpression expression) implements NativeStatement { }
    record Return(SourceLocation location, Optional<KeywordExpression> value) implements NativeStatement { }
    record Branch(SourceLocation location, KeywordExpression condition, List<NativeStatement> onTrue,
                  List<NativeStatement> onFalse) implements NativeStatement {
        public Branch {
            onTrue = List.copyOf(onTrue);
            onFalse = List.copyOf(onFalse);
        }
    }
}
