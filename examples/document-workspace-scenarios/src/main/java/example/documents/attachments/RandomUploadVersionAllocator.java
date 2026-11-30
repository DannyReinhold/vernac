// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import example.documents.attachments.domain.AllocatedUpload;
import example.documents.attachments.domain.UploadVersion;
import example.documents.attachments.domain.UploadVersionAllocator;
import example.documents.attachments.domain.WorkspaceDocumentId;
import org.springframework.stereotype.Component;

@Component
public final class RandomUploadVersionAllocator implements UploadVersionAllocator {
    @Override
    public AllocatedUpload allocateFor(WorkspaceDocumentId document) {
        var version = UploadVersion.create();
        return AllocatedUpload.of(version, version.value());
    }
}
