// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import example.documents.attachments.domain.AttachmentPhase;
import example.documents.attachments.domain.DocumentAttachment;
import example.documents.attachments.domain.DocumentAttachments;
import example.documents.attachments.usecase.AbandonAttachmentReservation;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.vernac.runtime.pagination.OffsetRequest;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

@Component
@EnableScheduling
public final class AbandonedAttachmentSweep {
    private static final Logger LOG = Logger.getLogger(AbandonedAttachmentSweep.class.getName());
    private static final OffsetRequest BATCH = OffsetRequest.ofOffset(0, 32);

    private final LocalUploadExclusion exclusion;
    private final TransactionTemplate read;
    private final DocumentAttachments attachments;
    private final AbandonAttachmentReservation abandon;
    private final List<TenantId> tenants;

    public AbandonedAttachmentSweep(LocalUploadExclusion exclusion, PlatformTransactionManager transactions,
            DocumentAttachments attachments, AbandonAttachmentReservation abandon,
            @Value("${workspace.attachments.recovery-tenants:}") String recoveryTenants) {
        this.exclusion = exclusion;
        this.read = new TransactionTemplate(transactions);
        this.read.setReadOnly(true);
        this.attachments = attachments;
        this.abandon = abandon;
        this.tenants = Arrays.stream(recoveryTenants.split(",")).map(String::strip)
                .filter(value -> !value.isEmpty()).map(TenantId::of).distinct().toList();
    }

    @Scheduled(fixedDelayString = "${workspace.attachments.recovery-delay-millis:60000}")
    public void sweepConfiguredTenants() {
        for (var tenant : tenants) {
            try {
                sweep(tenant);
            } catch (IOException | RuntimeException failed) {
                LOG.warning("Attachment reservation sweep failed and will be retried.");
            }
        }
    }

    void sweep(TenantId tenant) throws IOException {
        var available = exclusion.tryAcquire(tenant.value());
        if (available.isEmpty()) return;
        try (var lease = available.orElseThrow(); var scope = TenantContext.openVerified(tenant)) {
            var candidates = Objects.requireNonNull(read.execute(status ->
                    attachments.reservations(AttachmentPhase.RESERVED).page(BATCH).items().asList()
                            .stream().map(DocumentAttachment::id).toList()));
            for (var attachment : candidates) abandon.execute(attachment);
        }
    }
}
