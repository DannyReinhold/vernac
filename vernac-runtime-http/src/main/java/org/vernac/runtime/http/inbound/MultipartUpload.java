// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.Part;
import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** Moves one servlet multipart part through a bounded, synchronous application callback. */
@NullMarked
public final class MultipartUpload {
    private MultipartUpload() {}

    @FunctionalInterface
    public interface Transfer<T> {
        T receive(InputStream content) throws IOException;
    }

    public static <T> T transfer(Part part, long maximumBytes, Transfer<T> receiver) throws IOException {
        checkSize(part, maximumBytes);
        return transferContent(part, maximumBytes, receiver);
    }

    private static void checkSize(Part part, long maximumBytes) throws LimitExceeded {
        Objects.requireNonNull(part);
        if (maximumBytes < 1) throw new IllegalArgumentException("The upload byte limit must be positive.");
        if (part.getSize() > maximumBytes) throw new LimitExceeded();
    }

    private static <T> T transferContent(
            Part part, long maximumBytes, Transfer<T> receiver) throws IOException {
        Objects.requireNonNull(receiver);
        try (var input = new BoundedContent(part.getInputStream(), maximumBytes)) {
            T result = receiver.receive(input);
            if (input.read() != -1) throw new IOException("The upload receiver did not consume the complete part.");
            return result;
        }
    }

    /** A storage-owned staging handle. Closing it must discard any unpublished content. */
    public interface Stage<T> extends AutoCloseable {
        void write(InputStream content) throws IOException;

        /** Finalize verified transport content in staging or quarantine and return its reference. */
        T complete() throws IOException;

        @Override
        void close() throws IOException;
    }

    @FunctionalInterface
    public interface Staging<T> {
        Stage<T> open() throws IOException;
    }

    /** Storage completion runs only after the entire part passed the transport limit. */
    public static <T> T stage(Part part, long maximumBytes, Staging<T> storage) throws IOException {
        checkSize(part, maximumBytes);
        try (var stage = Objects.requireNonNull(storage.open())) {
            transferContent(part, maximumBytes, input -> {
                stage.write(input);
                return Boolean.TRUE;
            });
            return stage.complete();
        }
    }

    public static final class LimitExceeded extends IOException {
        private LimitExceeded() {
            super("The uploaded part exceeds its byte limit.");
        }
    }

    private static final class BoundedContent extends InputStream {
        private final InputStream input;
        private long remaining;
        private boolean closed;
        private boolean exceeded;

        private BoundedContent(InputStream input, long maximumBytes) {
            this.input = input;
            remaining = maximumBytes;
        }

        @Override
        public int read() throws IOException {
            checkOpen();
            int value = input.read();
            if (value >= 0) {
                if (remaining == 0) {
                    exceeded = true;
                    throw new LimitExceeded();
                }
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            checkOpen();
            if (length == 0) return 0;
            if (remaining == 0) return read();
            int count = input.read(bytes, offset, (int) Math.min(remaining, length));
            if (count > 0) remaining -= count;
            return count;
        }

        private void checkOpen() throws IOException {
            if (closed) throw new IOException("The upload stream is closed.");
            if (exceeded) throw new LimitExceeded();
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            input.close();
        }
    }
}
