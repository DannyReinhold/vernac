// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.vernac.runtime.http.inbound.AttachmentStorage.ScanVerdict;

class ClamAvAttachmentScannerTest {
    @Test
    void streamsTheExactBytesAndRecognizesCleanAndInfectedResponses() throws Exception {
        assertEquals(ScanVerdict.CLEAN, exchange("stream: OK\0", 3000));
        assertEquals(ScanVerdict.REJECTED, exchange("stream: Fixture-Signature FOUND\0", 3000));
    }

    @Test
    void protocolErrorsAndMissingVerdictsFailTheScan() {
        assertThrows(IOException.class, () -> exchange("INSTREAM size limit exceeded. ERROR\0", 3000));
        assertThrows(IOException.class, () -> exchange("stream: Heuristics.Limits.Exceeded FOUND\0", 3000));
        assertThrows(IOException.class, () -> exchange("stream: OK", 3000));
        assertThrows(IOException.class, () -> exchange(null, 300));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VERNAC_CLAMAV_TEST_HOST", matches = ".+")
    void realDaemonAcceptsCleanBytesAndRejectsTheHarmlessEicarSample() throws IOException {
        var scanner = new ClamAvAttachmentScanner(System.getenv("VERNAC_CLAMAV_TEST_HOST"), 3310, 30000);
        assertEquals(ScanVerdict.CLEAN, scanner.scan(new ByteArrayInputStream(new byte[] {1, 2, 3})));
        String eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
        assertEquals(ScanVerdict.REJECTED, scanner.scan(new ByteArrayInputStream(eicar.getBytes(StandardCharsets.US_ASCII))));
    }

    private ScanVerdict exchange(String reply, int timeoutMillis) throws Exception {
        byte[] content = new byte[10000];
        content[9999] = 7;
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var executor = Executors.newSingleThreadExecutor()) {
            server.setSoTimeout(5000);
            var received = executor.submit(() -> {
                try (var peer = server.accept()) {
                    peer.setSoTimeout(5000);
                    var input = new DataInputStream(peer.getInputStream());
                    assertEquals("zINSTREAM\0", new String(input.readNBytes(10), StandardCharsets.US_ASCII));
                    var buffer = new ByteArrayOutputStream();
                    for (int size; (size = input.readInt()) != 0; ) {
                        assertTrue(size > 0 && size <= 8192);
                        buffer.writeBytes(input.readNBytes(size));
                    }
                    if (reply == null) {
                        assertEquals(-1, input.read());
                    } else {
                        peer.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
                    }
                    return buffer.toByteArray();
                }
            });
            var scanner = new ClamAvAttachmentScanner(server.getInetAddress().getHostAddress(),
                    server.getLocalPort(), timeoutMillis);
            try {
                return scanner.scan(new ByteArrayInputStream(content));
            } finally {
                assertArrayEquals(content, received.get(6, TimeUnit.SECONDS));
            }
        }
    }
}
