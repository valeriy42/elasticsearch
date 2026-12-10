/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.repositories.s3;

import org.elasticsearch.cluster.metadata.ProjectId;
import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.repositories.blobstore.BlobStoreRepository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;

/** Evidence for spike elastic-workspace-prmu. Run with {@code --tests '*S3MlBundleIT.testBundle*'}. The fixture keeps blobs on the heap. */
public class S3MlBundleIT extends S3BlobStoreRepositoryTests {

    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    public void testBundleRoundTripConditionalWriteListDeleteAndStats() throws Exception {
        final String repoName = createRepository(randomRepositoryName());
        final BlobStoreRepository repo = (BlobStoreRepository) internalCluster().getCurrentMasterNodeInstance(RepositoriesService.class)
            .repository(ProjectId.DEFAULT, repoName);
        final BlobPath bundle = repo.basePath().add("ml-bundles").add("exp-1");
        final BlobContainer top = repo.blobStore().blobContainer(bundle);
        final BlobContainer state = repo.blobStore().blobContainer(bundle.add("jobs").add("j").add("state").add("model"));

        top.writeBlob(PURPOSE, "manifest.json", new BytesArray("{}".getBytes(StandardCharsets.UTF_8)), true);
        // A second writer for the same export name loses at manifest.json.
        boolean secondWriterRejected;
        try {
            top.writeBlob(PURPOSE, "manifest.json", new BytesArray("{\"other\":1}".getBytes(StandardCharsets.UTF_8)), true);
            secondWriterRejected = false;
        } catch (FileAlreadyExistsException e) {
            secondWriterRejected = true;
        } catch (IOException e) {
            logger.info("S3_SECOND_WRITER_IOEXCEPTION={}", e.toString());
            secondWriterRejected = true;
        }
        logger.info("S3_SECOND_WRITER_REJECTED={}", secondWriterRejected);

        final int docs = 6;
        final byte[] doc = new byte[16 * 1024 * 1024 - 64];
        Arrays.fill(doc, (byte) 'a');
        final MessageDigest expected = MessageDigest.getInstance("SHA-256");
        long t0 = System.nanoTime();
        for (int i = 1; i <= docs; i++) {
            state.writeBlob(PURPOSE, i + ".json", new BytesArray(doc.clone()), true);
            expected.update(doc);
        }
        long writeNs = System.nanoTime() - t0;
        top.writeBlobAtomic(PURPOSE, "checksums.json", new BytesArray("{}".getBytes(StandardCharsets.UTF_8)), true);

        t0 = System.nanoTime();
        final MessageDigest actual = MessageDigest.getInstance("SHA-256");
        long bytes = 0;
        for (int i = 1; i <= docs; i++) {
            try (InputStream in = state.readBlob(PURPOSE, i + ".json")) {
                byte[] buf = new byte[256 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) {
                    actual.update(buf, 0, r);
                    bytes += r;
                }
            }
        }
        long readNs = System.nanoTime() - t0;
        assertThat(actual.digest(), equalTo(expected.digest()));
        logger.info(
            "S3_BUNDLE_MIB={} write_s={} write_s_per_gib={} read_s={} read_s_per_gib={}",
            bytes >> 20,
            writeNs / 1e9,
            writeNs / 1e9 / (bytes / (double) (1L << 30)),
            readNs / 1e9,
            readNs / 1e9 / (bytes / (double) (1L << 30))
        );

        assertThat(top.listBlobs(PURPOSE).keySet(), containsInAnyOrder("manifest.json", "checksums.json"));
        assertThat(repo.blobStore().blobContainer(repo.basePath().add("ml-bundles")).children(PURPOSE).keySet(), containsInAnyOrder("exp-1"));
        logger.info("S3_STATS={}", repo.stats());

        top.delete(PURPOSE);
        assertTrue(repo.blobStore().blobContainer(repo.basePath().add("ml-bundles")).children(PURPOSE).isEmpty());
    }
}
