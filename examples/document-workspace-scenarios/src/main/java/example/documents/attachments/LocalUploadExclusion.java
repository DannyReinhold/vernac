// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.vernac.runtime.http.inbound.AttachmentUpload;

/** Shared only by processes on one host with the same private lock directory. */
@Component
public final class LocalUploadExclusion implements AttachmentUpload.Exclusion {
    private static final Set<Path> LOCAL = ConcurrentHashMap.newKeySet();
    private final Path directory;

    public LocalUploadExclusion(@Value("${workspace.attachments.lock-directory}") Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    @Override
    public AttachmentUpload.Lease acquire(UUID tenant) throws IOException {
        return tryAcquire(tenant).orElseThrow(AttachmentUpload.Busy::new);
    }

    public Optional<AttachmentUpload.Lease> tryAcquire(UUID tenant) throws IOException {
        Files.createDirectories(directory);
        var path = directory.toRealPath().resolve(tenant.toString());
        if (!LOCAL.add(path)) return Optional.empty();
        boolean retained = false;
        try {
            var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                var lock = channel.tryLock();
                if (lock == null) return Optional.empty();
                retained = true;
                var open = new AtomicBoolean(true);
                return Optional.of(() -> {
                    if (!open.getAndSet(false)) return;
                    try {
                        channel.close();
                    } finally {
                        LOCAL.remove(path);
                    }
                });
            } catch (OverlappingFileLockException busy) {
                return Optional.empty();
            } finally {
                if (!retained) channel.close();
            }
        } finally {
            if (!retained) LOCAL.remove(path);
        }
    }
}
