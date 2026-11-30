// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.http.inbound.MvcResponses;
import org.vernac.runtime.tenancy.TenancyException;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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

    @Test
    void bindsAuthorizedVersionToTheVerifiedTenantBeforeRendering(@TempDir Path root) throws Exception {
        var storage = new FileUploadStorage(root);
        var owner = TenantId.of(UUID.randomUUID());
        var otherTenant = TenantId.of(UUID.randomUUID());
        byte[] bytes = {1, 2, 3};
        UUID version;
        try (var stage = storage.staging(owner.value()).open()) {
            stage.write(new ByteArrayInputStream(bytes));
            version = stage.complete();
        }
        var approved = new MvcResponses.ApprovedVersion(version, "invoice.pdf");
        assertThrows(TenancyException.class, () -> MvcResponses.approvedAttachment(
                storage, () -> fail("Authorization requires a verified tenant")));

        ModelAndView download;
        try (var scope = TenantContext.openVerified(owner)) {
            assertTrue(MvcResponses.approvedAttachment(storage, Optional::empty).isEmpty());
            download = MvcResponses.approvedAttachment(storage, () -> {
                assertEquals(owner, TenantContext.requireTenant());
                return Optional.of(approved);
            }).orElseThrow();

            var response = new MockHttpServletResponse();
            assertThrows(NoSuchFileException.class, () -> render(download, response));
            assertNull(response.getHeader("Content-Disposition"));
        }

        storage.approve(owner.value(), version);
        try (var scope = TenantContext.openVerified(otherTenant)) {
            var foreign = MvcResponses.approvedAttachment(storage, () -> Optional.of(approved)).orElseThrow();
            var response = new MockHttpServletResponse();
            assertThrows(NoSuchFileException.class, () -> render(foreign, response));
            assertArrayEquals(new byte[0], response.getContentAsByteArray());

            var authorized = new MockHttpServletResponse();
            render(download, authorized);
            assertArrayEquals(bytes, authorized.getContentAsByteArray());
        }
    }

    private static void render(ModelAndView download, MockHttpServletResponse response) throws Exception {
        download.getView().render(Map.of(), new MockHttpServletRequest("GET", "/files/1"), response);
    }
}
