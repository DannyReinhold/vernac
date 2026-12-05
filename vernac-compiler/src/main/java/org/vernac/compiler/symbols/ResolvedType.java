// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.symbols;

import java.util.Objects;

/** Semantic identity after lookup. Java code generation does not guess from source strings. */
public sealed interface ResolvedType permits ResolvedType.MappingValue, ResolvedType.CompositeResult, ResolvedType.Page, ResolvedType.Builtin, ResolvedType.Declared, ResolvedType.VoidReturn {
    /** A completed application result, never a persisted domain field. */
    record Page(org.vernac.compiler.ast.TypeNode.PageKind kind, Declared collection, Declared element) implements ResolvedType {
        public Page { Objects.requireNonNull(kind); Objects.requireNonNull(collection); Objects.requireNonNull(element); }
    }
    /** An adapter-local transport value or a PATCH value with explicit update intent. */
    record MappingValue(org.vernac.compiler.mapping.ResolvedMapping.Type type,
                        boolean patch, boolean clearable) implements ResolvedType { }

    /** The generated nested result of one use case. */
    record CompositeResult(String namespace, String useCase) implements ResolvedType { }

    /** Only valid as a method return type. */
    record VoidReturn() implements ResolvedType { }
    record Builtin(Class<?> javaType) implements ResolvedType {
        public Builtin {
            Objects.requireNonNull(javaType);
            // TenantId can be bound by an explicit scenario fixture; it is not a domain scalar name.
            if (javaType != org.vernac.runtime.tenancy.TenantId.class
                    && BuiltinTypes.find(javaType.getSimpleName()).filter(javaType::equals).isEmpty()) {
                throw new IllegalArgumentException("Not an approved Vernac built-in: " + javaType.getName());
            }
        }
    }

    record Declared(TypeSymbol symbol) implements ResolvedType {
        public Declared {
            Objects.requireNonNull(symbol);
        }
    }
}
