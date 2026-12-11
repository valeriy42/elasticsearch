/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.BlobStore;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.Releasable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;

/**
 * POC: a {@link ZipEntrySink} that writes every entry as one blob under {@code root}. {@code manifest.json} claims the export name
 * ({@code failIfAlreadyExists}). {@code checksums.json} is written last and atomically, and it is the commit marker.
 */
public final class BlobEntrySink implements ZipEntrySink {

    public static final String MARKER = JobExportManifest.CHECKSUMS_ENTRY;

    private final BlobStore store;
    private final BlobPath root;
    private final OperationPurpose purpose;

    @Nullable
    private final String jobId;
    private final Runnable onClose;
    private volatile boolean complete;

    public BlobEntrySink(BlobStore store, BlobPath root, OperationPurpose purpose) {
        this(store, root, purpose, null, () -> {});
    }

    /** With a job ID, the two entries at the root (manifest and checksums) go to {@code jobs/<jobId>/} so each job has its own directory. */
    public BlobEntrySink(BlobStore store, BlobPath root, OperationPurpose purpose, @Nullable String jobId, Runnable onClose) {
        this.store = Objects.requireNonNull(store);
        this.root = Objects.requireNonNull(root);
        this.purpose = Objects.requireNonNull(purpose);
        this.jobId = jobId;
        this.onClose = onClose;
    }

    /** True once checksums.json was written, which is the marker of a complete job directory. */
    public boolean complete() {
        return complete;
    }

    private boolean draining;
    private Releasable pending;

    @Override
    public void write(String entryName, BytesReference content, Releasable onSent) {
        store(entryName, content);
        // The streamer starts the next read inside onSent. A direct call would keep every earlier state document on the stack, so the
        // release is deferred until the current write has returned.
        if (draining) {
            pending = onSent;
            return;
        }
        draining = true;
        try {
            onSent.close();
            while (pending != null) {
                Releasable next = pending;
                pending = null;
                next.close();
            }
        } finally {
            draining = false;
        }
    }

    private void store(String entryName, BytesReference content) {
        try {
            int slash = entryName.lastIndexOf('/');
            BlobPath path = root;
            if (slash < 0 && jobId != null) {
                path = path.add("jobs").add(jobId);
            } else if (slash >= 0) {
                for (String segment : entryName.substring(0, slash).split("/")) {
                    path = path.add(segment);
                }
            }
            BlobContainer container = store.blobContainer(path);
            String leaf = entryName.substring(slash + 1);
            if (MARKER.equals(entryName)) {
                container.writeBlobAtomic(purpose, leaf, content, true);
                complete = true;
            } else {
                container.writeBlob(purpose, leaf, content, true);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write [" + entryName + "]", e);
        }
    }

    @Override
    public void close() {
        onClose.run();
    }
}
