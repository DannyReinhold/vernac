// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.vernac.runtime.http.inbound.AttachmentStorage.ScanVerdict;

class ClamAvServiceIT {
    @Test
    void realDaemonAcceptsCleanBytesAndRejectsTheHarmlessEicarSample() throws IOException {
        var scanner = new ClamAvAttachmentScanner(System.getenv("VERNAC_CLAMAV_TEST_HOST"), 3310, 30000);
        assertEquals(ScanVerdict.CLEAN, scanner.scan(new ByteArrayInputStream(new byte[] {1, 2, 3})));
        String eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
        assertEquals(ScanVerdict.REJECTED, scanner.scan(new ByteArrayInputStream(eicar.getBytes(StandardCharsets.US_ASCII))));
    }
}
