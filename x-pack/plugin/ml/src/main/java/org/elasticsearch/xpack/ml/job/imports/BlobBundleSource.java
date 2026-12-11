/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.BlobStore;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;

/**
 * POC: reads a job bundle from the blobs that {@code BlobEntrySink} wrote. The commit marker must exist before the first entry is
 * returned. The entry list comes from the manifest, so the importer sees the same order as with a zip.
 */
public final class BlobBundleSource implements EntrySource {

    private final BlobStore store;
    private final BlobPath root;
    private final OperationPurpose purpose;
    @Nullable
    private final String jobId;
    private List<String> names;
    private int next;

    public BlobBundleSource(BlobStore store, BlobPath root, OperationPurpose purpose) {
        this(store, root, purpose, null);
    }

    /** With a job ID, manifest.json and checksums.json are read from {@code jobs/<jobId>/}, as {@code BlobEntrySink} wrote them. */
    public BlobBundleSource(BlobStore store, BlobPath root, OperationPurpose purpose, @Nullable String jobId) {
        this.store = store;
        this.root = root;
        this.purpose = purpose;
        this.jobId = jobId;
    }

    @Override
    @Nullable
    public BundleReader.Entry next() {
        try {
            if (names == null) {
                if (exists(JobExportManifest.CHECKSUMS_ENTRY) == false) {
                    throw new ImportFailure("bundle_complete", RestStatus.BAD_REQUEST, "the export has no checksums.json.");
                }
                names = new ArrayList<>();
                names.add(JobExportManifest.MANIFEST_ENTRY);
            }
            if (next >= names.size()) {
                return null;
            }
            BundleReader.Entry entry = read(names.get(next++));
            if (JobExportManifest.MANIFEST_ENTRY.equals(entry.name())) {
                names.addAll(ImportManifest.parse(entry.content()).entryNames());
                names.add(JobExportManifest.CHECKSUMS_ENTRY);
            }
            return entry;
        } catch (IOException e) {
            throw new ImportFailure("bundle_readable", RestStatus.BAD_REQUEST, "cannot read the export. " + e.getMessage(), e);
        }
    }

    private boolean exists(String entryName) throws IOException {
        return container(entryName).blobExists(purpose, leaf(entryName));
    }

    private BundleReader.Entry read(String entryName) throws IOException {
        try (InputStream in = container(entryName).readBlob(purpose, leaf(entryName))) {
            byte[] content = in.readNBytes(BundleReader.MAX_ENTRY_BYTES + 1);
            if (content.length > BundleReader.MAX_ENTRY_BYTES) {
                throw new ImportFailure("entry_too_large", RestStatus.BAD_REQUEST, "entry [" + entryName + "] is too large.");
            }
            return new BundleReader.Entry(entryName, content, BundleReader.sha256(content));
        } catch (NoSuchFileException e) {
            throw new ImportFailure("bundle_complete", RestStatus.BAD_REQUEST, "the entry [" + entryName + "] is missing.", e);
        }
    }

    private BlobContainer container(String entryName) {
        BlobPath path = root;
        int slash = entryName.lastIndexOf('/');
        if (slash < 0 && jobId != null) {
            path = path.add("jobs").add(jobId);
        } else if (slash >= 0) {
            for (String segment : entryName.substring(0, slash).split("/")) {
                path = path.add(segment);
            }
        }
        return store.blobContainer(path);
    }

    private static String leaf(String entryName) {
        return entryName.substring(entryName.lastIndexOf('/') + 1);
    }

    @Override
    public void close() {}
}
