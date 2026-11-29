// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.maven;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.vernac.runtime.http.inbound.MvcResponses;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BinaryAttachmentTest {
    @Test
    void streamsPrivateAttachmentAndClosesStorage() throws Exception {
        byte[] bytes = {0, 1, -1};
        var opened = new AtomicBoolean();
        var closed = new AtomicBoolean();
        var download = MvcResponses.binaryAttachment("Beleg März.pdf", () -> {
            opened.set(true);
            return new ByteArrayInputStream(bytes) {
                @Override public void close() { closed.set(true); }
            };
        });
        assertFalse(opened.get());
        var response = new MockHttpServletResponse();
        download.getView().render(Map.of(), new MockHttpServletRequest("GET", "/files/1"), response);
        assertTrue(opened.get());
        assertTrue(closed.get());
        assertArrayEquals(bytes, response.getContentAsByteArray());
        assertEquals("application/octet-stream", response.getContentType());
        assertEquals("private, no-store", response.getHeader("Cache-Control"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertTrue(response.getHeader("Content-Disposition").contains("filename*=UTF-8''Beleg%20M%C3%A4rz.pdf"));
    }

    @Test
    void validatesNamesAndClosesTheSourceOnReadFailure() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> MvcResponses.binaryAttachment("../file", () -> InputStream.nullInputStream()));
        assertThrows(IllegalArgumentException.class,
                () -> MvcResponses.binaryAttachment("file\r\nInjected", () -> InputStream.nullInputStream()));

        var closed = new AtomicBoolean();
        var download = MvcResponses.binaryAttachment("file", () -> new InputStream() {
            @Override public int read() throws IOException { throw new IOException("Test storage failure"); }
            @Override public void close() { closed.set(true); }
        });
        assertThrows(IOException.class, () -> download.getView().render(
                Map.of(), new MockHttpServletRequest("GET", "/files/1"), new MockHttpServletResponse()));
        assertTrue(closed.get());
    }
}
