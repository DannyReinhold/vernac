// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.vernac.runtime.http.inbound.AttachmentStorage;

@Component
public final class ClamAvAttachmentScanner implements AttachmentStorage.Scanner {
    private static final int MAX_REPLY_BYTES = 1024;
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();

    private final InetSocketAddress address;
    private final int timeoutMillis;

    public ClamAvAttachmentScanner(
            @Value("${workspace.clamav.host:clamav}") String host,
            @Value("${workspace.clamav.port:3310}") int port,
            @Value("${workspace.clamav.timeout-millis:30000}") int timeoutMillis) {
        if (host.isBlank() || port < 1 || port > 65535 || timeoutMillis < 1) {
            throw new IllegalArgumentException("Invalid ClamAV connection settings.");
        }
        this.address = InetSocketAddress.createUnresolved(host, port);
        this.timeoutMillis = timeoutMillis;
    }

    @Override
    public AttachmentStorage.ScanVerdict scan(InputStream content) throws IOException {
        try (var socket = new Socket()) {
            var deadline = DEADLINES.schedule(() -> closeExpired(socket), timeoutMillis, TimeUnit.MILLISECONDS);
            try {
                socket.connect(new InetSocketAddress(address.getHostString(), address.getPort()), timeoutMillis);
                socket.setSoTimeout(timeoutMillis);
                var output = new DataOutputStream(socket.getOutputStream());
                output.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
                byte[] buffer = new byte[8192];
                for (int read; (read = content.read(buffer)) != -1; ) {
                    if (read == 0) continue;
                    output.writeInt(read);
                    output.write(buffer, 0, read);
                }
                output.writeInt(0);
                output.flush();
                return verdict(socket.getInputStream());
            } finally {
                deadline.cancel(false);
            }
        }
    }

    private static AttachmentStorage.ScanVerdict verdict(InputStream response) throws IOException {
        byte[] buffer = new byte[MAX_REPLY_BYTES];
        for (int size = 0; size < buffer.length; size++) {
            int next = response.read();
            if (next < 0) break;
            if (next == 0) {
                String reply = new String(buffer, 0, size, StandardCharsets.US_ASCII);
                if (reply.equals("stream: OK")) return AttachmentStorage.ScanVerdict.CLEAN;
                if (reply.startsWith("stream: ") && reply.endsWith(" FOUND")
                        && !reply.startsWith("stream: Heuristics.Limits.Exceeded")) {
                    return AttachmentStorage.ScanVerdict.REJECTED;
                }
                break;
            }
            buffer[size] = (byte) next;
        }
        throw new IOException("ClamAV did not return a complete scan verdict.");
    }

    private static ScheduledThreadPoolExecutor deadlines() {
        var executor = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("workspace-clamav-deadlines").factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static void closeExpired(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // A scan is already completing or its socket has failed.
        }
    }
}
