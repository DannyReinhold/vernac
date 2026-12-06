// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Working storage allocated by native behaviors for one invocation. */
public final class NativeWorkValues {
    private NativeWorkValues() { }

    private static Object equalityKey(Object value) {
        return value instanceof BigDecimal decimal ? decimal.stripTrailingZeros() : Objects.requireNonNull(value);
    }

    public static final class Dictionary {
        private record Entry(Object key, Object value) { }
        private final LinkedHashMap<Object, Entry> entries = new LinkedHashMap<>();

        public Optional<Object> at(Object key) {
            var entry = entries.get(equalityKey(key));
            return entry == null ? Optional.empty() : Optional.of(entry.value());
        }

        public boolean includesKey(Object key) { return entries.containsKey(equalityKey(key)); }
        public int size() { return entries.size(); }
        public boolean isEmpty() { return entries.isEmpty(); }
        public Deque keys() {
            var keys = new Deque();
            entries.values().forEach(entry -> keys.addLast(entry.key()));
            return keys;
        }

        public boolean put(Object key, Object value) {
            entries.compute(equalityKey(key), (ignored, entry) ->
                    new Entry(entry == null ? key : entry.key(), Objects.requireNonNull(value)));
            return true;
        }

        public boolean removeKey(Object key) {
            entries.remove(equalityKey(key));
            return true;
        }
    }

    public static final class Deque implements Iterable<Object> {
        private final ArrayDeque<Object> elements = new ArrayDeque<>();

        public Optional<Object> first() { return Optional.ofNullable(elements.peekFirst()); }
        public Optional<Object> last() { return Optional.ofNullable(elements.peekLast()); }
        public int size() { return elements.size(); }
        public boolean isEmpty() { return elements.isEmpty(); }
        public boolean includes(Object item) {
            return elements.stream().anyMatch(element -> NativeValidation.decimalEquals(element, item));
        }

        public boolean addFirst(Object item) { elements.addFirst(item); return true; }
        public boolean addLast(Object item) { elements.addLast(item); return true; }
        public boolean removeFirst() { return elements.pollFirst() != null; }
        public boolean removeLast() { return elements.pollLast() != null; }

        @Override public Iterator<Object> iterator() { return List.copyOf(elements).iterator(); }
    }

    public static final class TextBuffer {
        private final StringBuilder content = new StringBuilder();

        public boolean append(String text) { content.append(text); return true; }
        public String contents() { return content.toString(); }
        public int size() { return content.length(); }
        public boolean isEmpty() { return content.isEmpty(); }
    }
}
