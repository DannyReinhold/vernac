// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Generated containment protocol, independent of tenant and persistence identity. */
@NullMarked
public final class AggregateMembership {
    public interface Member {
        AggregateMembership __vernacMembershipV1();
    }

    public record Identity(Class<?> type, Object id) {}

    private final Identity id;
    private final boolean root;
    private final Supplier<List<Object>> edges;
    private Runnable validation = () -> {};
    private List<AggregateMembership> children = List.of();
    private Set<AggregateMembership> parents = identities();
    private @Nullable AggregateMembership owner;

    public AggregateMembership(Identity id, boolean root, Supplier<List<Object>> edges) {
        this.id = id;
        this.root = root;
        this.edges = edges;
    }

    boolean isRoot() { return root; }

    public void finishConstruction(Runnable validation) {
        this.validation = validation;
        BehaviorModification.validateConstruction(validation);
        BehaviorModification.registerConstruction(this);
    }

    static void requireAuthority(AggregateMembership receiver, @Nullable AggregateMembership command) {
        if (receiver == command) return;
        if (receiver.root || (receiver.owner != null && receiver.owner != command)
                || (command != null && command.root && !reaches(command, receiver))) {
            throw new IllegalStateException("Modification requires the owning aggregate command for " + receiver.id);
        }
    }

    private static boolean reaches(AggregateMembership start, AggregateMembership target) {
        var seen = AggregateMembership.<AggregateMembership>identities();
        var pending = new ArrayDeque<AggregateMembership>();
        pending.add(start);
        while (!pending.isEmpty()) {
            var node = pending.removeLast();
            if (node == target) return true;
            if (seen.add(node)) pending.addAll(node.candidateChildren());
        }
        return false;
    }

    static Runnable prepare(List<AggregateMembership> participants, boolean validate) {
        var candidate = new java.util.LinkedHashMap<AggregateMembership, List<AggregateMembership>>();
        var pending = new ArrayDeque<>(participants);
        while (!pending.isEmpty()) {
            var node = pending.removeFirst();
            if (candidate.containsKey(node)) continue;
            var next = node.candidateChildren();
            candidate.put(node, next);
            pending.addAll(next);
            pending.addAll(node.children);
            pending.addAll(node.parents);
        }

        var incoming = new IdentityHashMap<AggregateMembership, Set<AggregateMembership>>();
        for (var node : candidate.keySet()) incoming.put(node, new LinkedHashSet<>());
        candidate.forEach((node, edges) -> edges.forEach(child -> incoming.get(child).add(node)));

        var owners = new IdentityHashMap<AggregateMembership, AggregateMembership>();
        for (var node : candidate.keySet()) {
            if (node.root) assign(node, node, candidate, owners, new HashMap<>(), identities());
        }
        for (var node : candidate.keySet()) {
            var nextOwner = owners.get(node);
            for (var parent : incoming.get(node)) {
                if (owners.get(parent) != nextOwner) {
                    throw new IllegalStateException("Containment crosses aggregate ownership between "
                            + parent.id + " and " + node.id);
                }
            }
        }
        if (validate) {
            var visited = AggregateMembership.<AggregateMembership>identities();
            for (var node : participants) {
                if (node.root) validate(node, candidate, visited);
            }
            for (var node : candidate.keySet()) validate(node, candidate, visited);
        }
        return () -> candidate.forEach((node, next) -> {
            node.children = next;
            node.parents = incoming.get(node);
            node.owner = owners.get(node);
        });
    }

    private static void validate(AggregateMembership node,
            Map<AggregateMembership, List<AggregateMembership>> graph, Set<AggregateMembership> visited) {
        if (!visited.add(node)) return;
        for (var child : graph.get(node)) validate(child, graph, visited);
        node.validation.run();
    }

    private static void assign(AggregateMembership node, AggregateMembership root,
            Map<AggregateMembership, List<AggregateMembership>> graph,
            Map<AggregateMembership, AggregateMembership> owners, Map<Identity, AggregateMembership> ids,
            Set<AggregateMembership> path) {
        if (path.contains(node)) throw new IllegalStateException("Containment cycle at " + node.id);
        var previous = owners.putIfAbsent(node, root);
        if ((previous != null && previous != root) || (node.owner != null && node.owner != root)) {
            throw new IllegalStateException("Competing aggregate owners for " + node.id);
        }
        if (previous != null) return;
        var sameId = ids.putIfAbsent(node.id, node);
        if (sameId != null && sameId != node) {
            throw new IllegalStateException("Distinct contained instances share identity " + node.id);
        }
        path.add(node);
        for (var child : graph.get(node)) assign(child, root, graph, owners, ids, path);
        path.remove(node);
    }

    private List<AggregateMembership> candidateChildren() {
        var result = new ArrayList<AggregateMembership>();
        for (var edge : edges.get()) {
            if (!(edge instanceof Member member)) {
                throw new IllegalStateException("Rebuild " + edge.getClass().getName()
                        + " with aggregate membership support");
            }
            result.add(member.__vernacMembershipV1());
        }
        return result;
    }

    private static <T> Set<T> identities() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
