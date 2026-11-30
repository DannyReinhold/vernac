// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

class S3AttachmentStorageServiceIT {
    @Test
    void implementsTheLifecycleAgainstAnActualS3CompatibleService(@TempDir Path spool) throws Exception {
        try (var client = S3Client.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create(System.getenv("VERNAC_S3_TEST_ENDPOINT")))
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        System.getenv("VERNAC_S3_TEST_ACCESS_KEY"), System.getenv("VERNAC_S3_TEST_SECRET_KEY"))))
                .build()) {
            String bucket = "vernac-fixture-" + UUID.randomUUID();
            client.createBucket(request -> request.bucket(bucket));
            S3AttachmentStorageTest.verifyLifecycle(client, bucket, spool);
            client.deleteBucket(request -> request.bucket(bucket));
        }
    }
}
