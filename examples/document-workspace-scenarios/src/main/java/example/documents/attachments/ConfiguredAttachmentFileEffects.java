// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import example.documents.attachments.domain.AttachmentFileEffects;
import example.documents.attachments.domain.AttachmentScanFinding;
import example.documents.attachments.domain.UploadVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.stereotype.Component;
import org.vernac.runtime.http.inbound.AttachmentStorage;
import org.vernac.runtime.http.inbound.AttachmentWork;

@Component
public final class ConfiguredAttachmentFileEffects implements AttachmentFileEffects {
    private final AttachmentWork work;
    private final AttachmentStorage.Scanner scanner;

    public ConfiguredAttachmentFileEffects(AttachmentStorage storage, AttachmentStorage.Scanner scanner) {
        this.work = new AttachmentWork(storage);
        this.scanner = scanner;
    }

    @Override
    public AttachmentScanFinding scan(UploadVersion version) {
        try {
            return switch (work.scan(version.value(), scanner)) {
                case CLEAN -> AttachmentScanFinding.CLEAN;
                case REJECTED -> AttachmentScanFinding.REJECTED;
            };
        } catch (IOException failed) {
            throw new UncheckedIOException("Attachment scan failed", failed);
        }
    }

    @Override
    public void promote(UploadVersion version) {
        try {
            work.approve(version.value());
        } catch (IOException failed) {
            throw new UncheckedIOException("Attachment promotion failed", failed);
        }
    }

    @Override
    public void discard(UploadVersion version) {
        try {
            work.discardRetired(version.value());
        } catch (IOException failed) {
            throw new UncheckedIOException("Attachment deletion failed", failed);
        }
    }

    @Override
    public void discardAbandoned(UploadVersion version) {
        try {
            work.discardAbandonedUpload(version.value());
        } catch (IOException failed) {
            throw new UncheckedIOException("Abandoned upload cleanup failed", failed);
        }
    }
}
