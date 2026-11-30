// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AggregateInvariantAcceptanceTest {
    private static final class Node implements AggregateMembership.Member {
        private final AggregateMembership membership;
        private final int limit;
        private List<Node> children;
        private int value;
        private int validations;
        private int edgeVisits;

        Node(int id, boolean root, int limit, List<Node> children) {
            this.limit = limit;
            this.children = children;
            membership = new AggregateMembership(new AggregateMembership.Identity(Node.class, id), root, () -> {
                var edges = BehaviorModification.read(this, "children", this.children);
                edgeVisits += edges.size();
                return new ArrayList<>(edges);
            });
            membership.finishConstruction(this::validate);
        }

        private void validate() {
            validations++;
            int total = 0;
            for (Node child : BehaviorModification.read(this, "children", children))
                total += BehaviorModification.read(child, "value", child.value);
            if (total > limit || BehaviorModification.read(this, "value", value) < 0)
                throw new DomainValidationException("Capacity exceeded");
        }

        void change(Node child, int next, List<Node> edges) {
            BehaviorModification.run(this, this::validate, () -> {
                if (child != null) child.set(next);
                if (edges != null) BehaviorModification.stage(this, "children", edges, proposed -> children = proposed);
            });
        }

        private void set(int next) {
            BehaviorModification.run(this, this::validate,
                    () -> BehaviorModification.stage(this, "value", next, proposed -> value = proposed));
        }

        @Override public AggregateMembership __vernacMembershipV1() { return membership; }
    }

    private record Graph(Node root, List<Node> branches, List<Node> leaves) {}

    @Test void seededCommandsAgreeWithIndependentCapacityAndMembershipModel() {
        for (long seed : new long[]{7, 19, 401, 20261129}) {
            var random = new Random(seed);
            var leaves = new ArrayList<Node>();
            for (int i = 0; i < 8; i++) leaves.add(new Node(i, false, 99, List.of()));
            var branches = new ArrayList<Node>();
            var topology = new ArrayList<List<Integer>>();
            var limits = new ArrayList<Integer>();
            for (int i = 0; i < 5; i++) {
                var indices = random.ints(5, 0, leaves.size()).boxed().toList();
                int limit = random.nextInt(11, 21);
                topology.add(indices);
                limits.add(limit);
                branches.add(new Node(100 + i, false, limit, indices.stream().map(leaves::get).toList()));
            }
            var root = new Node(999, true, 99, branches);
            Map<Integer, Integer> published = Map.of();
            var history = new ArrayList<String>();
            for (int step = 0; step < 80; step++) {
                int leaf = random.nextInt(leaves.size());
                int value = random.nextInt(11);
                if (topology.stream().noneMatch(indices -> indices.contains(leaf))) continue;
                history.add(leaf + "=" + value);
                String context = "seed=" + seed + ", commands=" + history;
                var proposed = new TreeMap<>(published);
                proposed.put(leaf, value);
                boolean valid = true;
                for (int i = 0; i < limits.size(); i++) {
                    int total = topology.get(i).stream().mapToInt(index -> proposed.getOrDefault(index, 0)).sum();
                    valid &= total <= limits.get(i);
                }
                Node target = leaves.get(leaf);
                if (valid) {
                    assertDoesNotThrow(() -> root.change(target, value, null), context);
                    published = Map.copyOf(proposed);
                } else {
                    assertThrows(DomainValidationException.class, () -> root.change(target, value, null), context);
                }
                for (int i = 0; i < leaves.size(); i++) assertEquals(published.getOrDefault(i, 0), leaves.get(i).value, context);
                assertThrows(IllegalStateException.class, () -> target.set(0), context);
            }
        }
    }

    @Test void rejectedTopologyKeepsEdgesAndOwnership() {
        var child = new Node(1, false, 99, List.of());
        var sameId = new Node(1, false, 99, List.of());
        var branch = new Node(2, false, 99, List.of(child));
        var root = new Node(3, true, 0, List.of(branch, child, child));
        var committed = root.children;
        assertThrows(IllegalStateException.class, () -> root.change(null, 0, List.of(branch, child, sameId)));
        assertSame(committed, root.children);
        assertThrows(IllegalStateException.class, () -> root.change(null, 0, List.of(child)));
        assertSame(committed, root.children);
        root.change(null, 0, List.of());
        assertDoesNotThrow(() -> child.set(1));
        assertDoesNotThrow(() -> sameId.set(1));
    }

    private static Graph benchmarkGraph(String shape, int size) {
        var leaves = new ArrayList<Node>();
        var branches = new ArrayList<Node>();
        Node previous = null;
        for (int i = 0; i < size; i++) {
            var node = new Node(i, false, Integer.MAX_VALUE,
                    shape.equals("chain") && previous != null ? List.of(previous) : List.of());
            leaves.add(node);
            previous = node;
        }
        List<Node> edges = leaves;
        if (shape.equals("chain") && previous != null) edges = List.of(previous);
        if (shape.equals("diamond") && previous != null) {
            for (int i = 0; i < size; i++)
                branches.add(new Node(size + i, false, Integer.MAX_VALUE, List.of(leaves.get(i), leaves.getFirst())));
            edges = branches;
        }
        var root = new Node(-1, true, 10, edges);
        return new Graph(root, branches, leaves);
    }

    public static void main(String[] arguments) {
        var allocation = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        System.out.println("shape,n,operation,p50_ns,p95_ns,bytes_per_op,validators_per_op,edge_visits_per_op");
        for (int size : new int[]{0, 10, 100, 1000}) {
            for (String shape : size == 0 ? List.of("root") : List.of("fanout", "chain", "diamond")) {
                for (String operation : size == 0 ? List.of("noop") : List.of("noop", "valid", "reject", "attach_detach")) {
                    var graph = benchmarkGraph(shape, size);
                    var root = graph.root();
                    var leaf = size == 0 ? null : graph.leaves().getLast();
                    var original = root.children;
                    var alternative = new Node(-2, false, Integer.MAX_VALUE, List.of());
                    var expanded = new ArrayList<>(original);
                    expanded.add(alternative);
                    Runnable command = switch (operation) {
                        case "valid" -> () -> root.change(leaf, leaf.value == 0 ? 1 : 0, null);
                        case "reject" -> () -> {
                            try {
                                root.change(leaf, -1, null);
                                throw new AssertionError("Expected invariant rejection");
                            } catch (DomainValidationException expected) {
                                // The benchmark times normal invariant rejection.
                            }
                        };
                        case "attach_detach" -> () -> root.change(null, 0, root.children == original ? expanded : original);
                        default -> () -> root.change(null, 0, null);
                    };
                    for (int i = 0; i < 120; i++) command.run();
                    var nodes = new ArrayList<>(graph.branches());
                    nodes.addAll(graph.leaves());
                    nodes.add(root);
                    nodes.add(alternative);
                    long checks = nodes.stream().mapToLong(node -> node.validations).sum();
                    long visits = nodes.stream().mapToLong(node -> node.edgeVisits).sum();
                    var timings = new long[400];
                    long used = allocation.getThreadAllocatedBytes(thread);
                    for (int i = 0; i < timings.length; i++) {
                        long start = System.nanoTime();
                        command.run();
                        timings[i] = System.nanoTime() - start;
                    }
                    used = allocation.getThreadAllocatedBytes(thread) - used;
                    checks = nodes.stream().mapToLong(node -> node.validations).sum() - checks;
                    visits = nodes.stream().mapToLong(node -> node.edgeVisits).sum() - visits;
                    Arrays.sort(timings);
                    System.out.printf("%s,%d,%s,%d,%d,%d,%d,%d%n", shape, size, operation,
                            timings[199], timings[379], used / timings.length, checks / timings.length, visits / timings.length);
                }
            }
        }
    }
}
