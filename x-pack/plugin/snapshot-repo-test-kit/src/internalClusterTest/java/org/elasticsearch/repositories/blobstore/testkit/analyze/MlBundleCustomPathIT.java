/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.repositories.blobstore.testkit.analyze;

import org.elasticsearch.cluster.metadata.ProjectId;
import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.repositories.blobstore.BlobStoreRepository;
import org.elasticsearch.repositories.blobstore.testkit.SnapshotRepositoryTestKit;
import org.elasticsearch.snapshots.AbstractSnapshotIntegTestCase;
import org.elasticsearch.xpack.core.LocalStateCompositeXPackPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/** Evidence for spike elastic-workspace-prmu: what snapshot delete, cleanup repository and repository analysis do to custom blobs. */
public class MlBundleCustomPathIT extends AbstractSnapshotIntegTestCase {

    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    @Override
    protected Collection<Class<? extends Plugin>> nodePlugins() {
        return List.of(LocalStateCompositeXPackPlugin.class, SnapshotRepositoryTestKit.class);
    }

    private BlobStoreRepository repo(String name) {
        return (BlobStoreRepository) internalCluster().getCurrentMasterNodeInstance(RepositoriesService.class)
            .repository(ProjectId.DEFAULT, name);
    }

    private static void put(BlobContainer container, String name) throws IOException {
        container.writeBlob(PURPOSE, name, new BytesArray(("x-" + name).getBytes(StandardCharsets.UTF_8)), true);
    }

    public void testCustomPathsAgainstSnapshotLifecycle() throws Exception {
        Path location = randomRepoPath();
        createRepository("repo", "fs", location);
        BlobStoreRepository repo = repo("repo");

        // A bundle in a nested custom path under the repository base path, and three blobs that could collide with repository files.
        BlobPath bundle = repo.basePath().add("ml-bundles").add("exp-1");
        put(repo.blobStore().blobContainer(bundle), "manifest.json");
        put(repo.blobStore().blobContainer(bundle.add("jobs").add("j").add("state").add("model")), "1.json");
        put(repo.blobStore().blobContainer(bundle), "checksums.json");
        BlobContainer root = repo.blobStore().blobContainer(repo.basePath());
        put(root, "ml-root-blob.json"); // root blob with an unknown name
        put(root, "snap-looks-like-a-snapshot.dat"); // root blob with a snapshot-metadata name for an unknown snapshot UUID
        BlobContainer indices = repo.blobStore().blobContainer(repo.basePath().add("indices"));
        put(repo.blobStore().blobContainer(repo.basePath().add("indices").add("ml-under-indices")), "blob.json");

        createIndexWithRandomDocs("idx", between(10, 50));
        createFullSnapshot("repo", "s1");
        createFullSnapshot("repo", "s2");
        assertAcked(clusterAdmin().prepareDeleteSnapshot(TEST_REQUEST_TIMEOUT, "repo", "s1").get());
        clusterAdmin().prepareCleanupRepository(TEST_REQUEST_TIMEOUT, TEST_REQUEST_TIMEOUT, "repo").get();

        assertThat(
            "custom directory under the base path survives snapshot delete and cleanup",
            repo.blobStore().blobContainer(bundle).listBlobs(PURPOSE).keySet(),
            containsInAnyOrder("manifest.json", "checksums.json")
        );
        assertThat(
            repo.blobStore().blobContainer(bundle.add("jobs").add("j").add("state").add("model")).listBlobs(PURPOSE).keySet(),
            containsInAnyOrder("1.json")
        );
        assertThat("unknown root blob survives", root.listBlobs(PURPOSE).keySet(), hasItem("ml-root-blob.json"));
        assertThat(
            "root blob that looks like snapshot metadata for an unknown UUID is deleted by cleanup",
            root.listBlobs(PURPOSE).keySet(),
            not(hasItem("snap-looks-like-a-snapshot.dat"))
        );
        assertThat("directory under indices/ is deleted as a stale index", indices.children(PURPOSE).keySet(), not(hasItem("ml-under-indices")));

        // Repository analysis writes and deletes its own temp-analysis-* directory under the base path.
        RepositoryAnalyzeAction.Request request = new RepositoryAnalyzeAction.Request("repo");
        request.blobCount(5);
        request.maxBlobSize(org.elasticsearch.common.unit.ByteSizeValue.ofKb(64));
        request.maxTotalDataSize(org.elasticsearch.common.unit.ByteSizeValue.ofKb(256));
        request.timeout(SAFE_AWAIT_TIMEOUT);
        safeAwait((org.elasticsearch.action.ActionListener<RepositoryAnalyzeAction.Response> l) -> client().execute(RepositoryAnalyzeAction.INSTANCE, request, l));
        assertThat(
            "repository analysis leaves the custom directory alone and removes its own",
            repo.blobStore().blobContainer(repo.basePath()).children(PURPOSE).keySet().stream().filter(n -> n.startsWith("temp-analysis")).toList().size(),
            equalTo(0)
        );
        assertThat(repo.blobStore().blobContainer(bundle).listBlobs(PURPOSE).keySet(), containsInAnyOrder("manifest.json", "checksums.json"));

        // Deleting the last snapshot empties indices/ and root metadata. The custom directory still stays.
        assertAcked(clusterAdmin().prepareDeleteSnapshot(TEST_REQUEST_TIMEOUT, "repo", "s2").get());
        assertThat(repo.blobStore().blobContainer(bundle).listBlobs(PURPOSE).keySet(), containsInAnyOrder("manifest.json", "checksums.json"));

        // Verify repository writes and removes tests-<seed>.
        clusterAdmin().prepareVerifyRepository(TEST_REQUEST_TIMEOUT, TEST_REQUEST_TIMEOUT, "repo").get();
        assertThat(repo.blobStore().blobContainer(bundle).listBlobs(PURPOSE).keySet(), containsInAnyOrder("manifest.json", "checksums.json"));
    }

    public void testReadOnlyRepositoryAtBlobLevel() throws Exception {
        Path location = randomRepoPath();
        createRepository("rw", "fs", location);
        BlobStoreRepository rw = repo("rw");
        createIndexWithRandomDocs("idx", 5);
        createFullSnapshot("rw", "s1");
        BlobPath bundle = rw.basePath().add("ml-bundles").add("exp-1");
        put(rw.blobStore().blobContainer(bundle), "manifest.json");

        createRepository("ro", "fs", Settings.builder().put("location", location).put("readonly", true), false);
        BlobStoreRepository ro = repo("ro");
        assertTrue(ro.isReadOnly());
        assertThat(ro.blobStore().blobContainer(bundle).listBlobs(PURPOSE).keySet(), containsInAnyOrder("manifest.json"));
        try (var in = ro.blobStore().blobContainer(bundle).readBlob(PURPOSE, "manifest.json")) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8), equalTo("x-manifest.json"));
        }
        // The flag protects snapshot operations in BlobStoreRepository. It does not stop a caller that holds the blob container.
        boolean existingDirWriteAllowed;
        try {
            put(ro.blobStore().blobContainer(bundle), "written-through-readonly.json");
            existingDirWriteAllowed = true;
        } catch (IOException e) {
            existingDirWriteAllowed = false;
        }
        logger.info("READONLY_BLOB_WRITE_INTO_EXISTING_DIR_ALLOWED={}", existingDirWriteAllowed);
        boolean newDirWriteAllowed;
        try {
            put(ro.blobStore().blobContainer(ro.basePath().add("ml-bundles").add("exp-new")), "manifest.json");
            newDirWriteAllowed = true;
        } catch (IOException e) {
            newDirWriteAllowed = false;
        }
        logger.info("READONLY_BLOB_WRITE_INTO_NEW_DIR_ALLOWED={}", newDirWriteAllowed);
        expectThrows(
            IllegalArgumentException.class,
            () -> clusterAdmin().prepareCleanupRepository(TEST_REQUEST_TIMEOUT, TEST_REQUEST_TIMEOUT, "ro").get()
        );
    }
}
