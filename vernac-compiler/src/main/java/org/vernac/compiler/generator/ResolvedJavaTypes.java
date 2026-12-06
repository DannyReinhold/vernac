// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.generator;

import com.palantir.javapoet.ClassName;
import com.palantir.javapoet.TypeName;
import org.vernac.compiler.symbols.ResolvedType;
import org.vernac.compiler.symbols.TypeIdentity;
import org.vernac.compiler.symbols.JavaTypeNames;

/** Converts semantic type identities to JavaPoet types without name lookup. */
public final class ResolvedJavaTypes {
    private ResolvedJavaTypes() { }

    public static ClassName domainClass(TypeIdentity identity) {
        return ClassName.get(JavaTypeNames.domainPackage(identity), identity.name());
    }

    public static TypeName javaType(ResolvedType type) {
        return switch (type) {
            case ResolvedType.WorkValue work -> TypeName.get(work.kind().javaType());
            case ResolvedType.Builtin builtin -> TypeName.get(builtin.javaType());
            case ResolvedType.MappingValue value -> value.type().javaType();
            case ResolvedType.CompositeResult result -> ClassName.get(result.namespace() + ".usecase", result.useCase(), "Result");
            case ResolvedType.VoidReturn ignored -> TypeName.VOID;
            case ResolvedType.Page page -> com.palantir.javapoet.ParameterizedTypeName.get(
                    ClassName.get("org.vernac.runtime.pagination",page.kind().javaName()),javaType(page.element()),javaType(page.collection()));
            case ResolvedType.Declared declared -> switch (declared.symbol().kind()) {
                case EVENT, ID, VALUE_OBJECT, ENUM, COLLECTION, ENTITY, AGGREGATE, DOMAIN_SERVICE, REPOSITORY, PORT -> domainClass(declared.symbol().identity());
                case PERMISSION -> ClassName.get(declared.symbol().identity().namespace()+".authorization", declared.symbol().identity().name());
                default -> throw new IllegalArgumentException("No reviewed Java mapping for " + declared.symbol().kind());
            };
        };
    }
}
