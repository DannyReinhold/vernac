// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import org.vernac.runtime.events.EventContext;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Synchronous candidate state for generated modify calls on the current thread. */
@NullMarked
public final class BehaviorModification {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> READ_ONLY = new ThreadLocal<>();
    private BehaviorModification() { }

    public static void run(Object owner, Runnable validation, Runnable body) {
        run(owner, validation, time -> {}, body);
    }
    public static <T> T execute(Object owner, Runnable validation, Supplier<T> body) {
        return execute(owner, validation, time -> {}, body);
    }
    public static void run(Object owner, Runnable validation, Consumer<Instant> afterChange, Runnable body) {
        execute(owner, validation, afterChange, () -> { body.run(); return null; });
    }
    public static <T> T execute(Object owner, Runnable validation, Consumer<Instant> afterChange, Supplier<T> body) {
        Scope scope = CURRENT.get();
        if (Boolean.TRUE.equals(READ_ONLY.get()) || (scope != null && scope.validating)) {
            var failure = new IllegalStateException("Cannot invoke modify behavior in a read-only phase");
            if (scope != null && scope.nestedFailure == null) scope.nestedFailure = failure;
            throw failure;
        }
        boolean outermost = scope == null;
        if (scope == null) {
            scope = new Scope();
            if (owner instanceof AggregateMembership.Member member) scope.command = member.__vernacMembershipV1();
            CURRENT.set(scope);
        }
        Entry entry = scope.owners.get(owner);
        if (entry == null) {
            entry = new Entry(validation, afterChange, owner instanceof AggregateMembership.Member);
            scope.owners.put(owner, entry);
            scope.entries.add(entry);
        }
        scope.stack.add(entry);
        try {
            if (owner instanceof AggregateMembership.Member member) {
                var membership = member.__vernacMembershipV1();
                if (!outermost || !membership.isRoot()) {
                    AggregateMembership.requireAuthority(membership, outermost ? null : scope.command);
                }
                scope.memberships.add(membership);
            }
            T result = body.get();
            if (outermost) {
                if (scope.nestedFailure != null)
                    throw new IllegalStateException("A nested Vernac modification failed", scope.nestedFailure);
                scope.validating = true;
                if (scope.entries.stream().anyMatch(e -> e.changed)) scope.timestamp = Instant.now();
                var publishMembership = AggregateMembership.prepare(scope.memberships, true);
                for (int i = scope.entries.size() - 1; i >= 0; i--) {
                    var participant = scope.entries.get(i);
                    if (!participant.generated) participant.validation.run();
                }
                if (scope.nestedFailure != null)
                    throw new IllegalStateException("A nested Vernac modification failed", scope.nestedFailure);
                if (!scope.events.isEmpty()) EventContext.requirePublicationContext();
                for (Entry participant : scope.entries)
                    for (var write : participant.writes.values()) write.publish().run();
                publishMembership.run();
                Instant timestamp = scope.timestamp;
                if (timestamp != null) {
                    for (Entry e : scope.entries) if (e.changed) e.afterChange.accept(timestamp);
                }
                if (!scope.events.isEmpty()) {
                    // Listeners run after publication and may start their own modification.
                    scope.active = false;
                    CURRENT.remove();
                    for (DomainEvent event : scope.events) EventContext.emit(event);
                }
            }
            return result;
        } catch (RuntimeException | Error failure) {
            if (!outermost && scope.nestedFailure == null) scope.nestedFailure = failure;
            throw failure;
        } finally {
            scope.stack.removeLast();
            if (outermost) { scope.active = false; CURRENT.remove(); }
        }
    }

    /** Reads a candidate during behavior and validation, or the committed value otherwise. */
    @SuppressWarnings("unchecked") // The generated getter and setter share the same field type and key.
    public static <T extends @Nullable Object> T read(Object owner, String field, T committed) {
        var scope = CURRENT.get();
        var entry = scope == null ? null : scope.owners.get(owner);
        var write = entry == null ? null : entry.writes.get(field);
        return write == null ? committed : (T) write.value();
    }

    /** Stages a generated field assignment and retains the owner instance for publication. */
    public static <T extends @Nullable Object> void stage(Object owner, String field, T value, Consumer<T> publish) {
        var scope = CURRENT.get();
        if (scope != null && owner instanceof AggregateMembership.Member member) {
            AggregateMembership.requireAuthority(member.__vernacMembershipV1(), scope.command);
        }
        changed(owner);
        scope.owners.get(owner).writes.put(field, new Write(value, () -> publish.accept(value)));
    }

    public static <T> T readOnly(Supplier<T> body) {
        if (Boolean.TRUE.equals(READ_ONLY.get())) return body.get();
        READ_ONLY.set(true);
        try {
            return body.get();
        } finally {
            READ_ONLY.remove();
        }
    }

    public static void readOnly(Runnable body) {
        readOnly(() -> { body.run(); return null; });
    }

    static void validateConstruction(Runnable validation) {
        readOnly(validation);
    }

    public static Instant updatedAt(Object owner, Instant committed) {
        var scope = CURRENT.get();
        if (scope == null || scope.timestamp == null) return committed;
        var entry = scope.owners.get(owner);
        return entry != null && entry.changed ? scope.timestamp : committed;
    }

    public static void requireOutsideCandidate() {
        var scope = CURRENT.get();
        if (scope != null || Boolean.TRUE.equals(READ_ONLY.get())) {
            var failure = new IllegalStateException("External effects require completion of the domain command");
            if (scope != null && scope.nestedFailure == null) scope.nestedFailure = failure;
            throw failure;
        }
    }

    static void registerConstruction(AggregateMembership membership) {
        var scope = CURRENT.get();
        if (scope == null) AggregateMembership.prepare(java.util.List.of(membership), false).run();
        else {
            if (scope.validating) throw new IllegalStateException("Cannot construct a mutable graph during validation");
            scope.memberships.add(membership);
        }
    }

    public static void emit(DomainEvent event) {
        var scope = CURRENT.get();
        if (scope == null || scope.validating || !scope.active || Boolean.TRUE.equals(READ_ONLY.get()))
            throw new IllegalStateException("No writable Vernac modification context for event");
        scope.events.add(java.util.Objects.requireNonNull(event, "event"));
    }

    private record Write(@Nullable Object value, Runnable publish) { }

    /** Called after an effective write. Active enclosing modify calls observe descendant changes. */
    public static void changed(Object owner) {
        Scope scope = CURRENT.get();
        if (scope == null || scope.validating || !scope.active || !scope.owners.containsKey(owner) || Boolean.TRUE.equals(READ_ONLY.get()))
            throw new IllegalStateException("No writable Vernac modification context for owner");
        scope.owners.get(owner).changed = true;
        for (Entry entry : scope.stack) entry.changed = true;
    }

    /** A retained write facade cannot join a later invocation. */
    public static Runnable accessGuard() {
        Scope scope = CURRENT.get();
        if (scope == null) throw new IllegalStateException("No active Vernac modify behavior");
        return () -> {
            if (!scope.active || scope.validating || CURRENT.get() != scope || Boolean.TRUE.equals(READ_ONLY.get()))
                throw new IllegalStateException("Vernac behavior access is closed or not writable");
        };
    }
    private static final class Entry {
        final Runnable validation;
        final Consumer<Instant> afterChange;
        final LinkedHashMap<String, Write> writes = new LinkedHashMap<>();
        final boolean generated;
        boolean changed;
        Entry(Runnable validation, Consumer<Instant> afterChange, boolean generated) {
            this.validation = validation;
            this.afterChange = afterChange;
            this.generated = generated;
        }
    }
    private static final class Scope {
        final IdentityHashMap<Object, Entry> owners = new IdentityHashMap<>();
        final ArrayList<Entry> entries = new ArrayList<>();
        final ArrayList<Entry> stack = new ArrayList<>();
        final ArrayList<DomainEvent> events = new ArrayList<>();
        final ArrayList<AggregateMembership> memberships = new ArrayList<>();
        @Nullable AggregateMembership command;
        @Nullable Instant timestamp;
        @Nullable Throwable nestedFailure;
        boolean active = true;
        boolean validating;
    }
}
