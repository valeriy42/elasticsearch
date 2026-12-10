/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.hash.MessageDigests;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.json.JsonXContent;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Writes a job bundle entry by entry. The next state document is read only after the previous entry is sent, so at most one state
 * document is in memory. {@code checksums.json} is the last entry. A stream that ends without it is truncated.
 */
public final class JobExportStreamer {

    private static final Logger logger = LogManager.getLogger(JobExportStreamer.class);

    /** The bytes of a state document {@code _source}, or null if the document does not exist. */
    public interface StateReader {
        void read(String docId, ActionListener<BytesReference> listener);

        /** Reads the document and fails if a later write replaced the one at {@code expected}. */
        default void readAt(String docId, StatePos expected, ActionListener<BytesReference> listener) {
            read(docId, listener);
        }
    }

    /** A categorizer document was replaced by a later persist after the preflight check. */
    public static final class StateReplacedException extends RuntimeException {
        public StateReplacedException(String message) {
            super(message);
        }
    }

    /** Reads the job's current snapshot ID again. Null means the job has none. */
    public interface SnapshotIdReader {
        void currentSnapshotId(ActionListener<String> listener);
    }

    /**
     * Everything the streamer writes before and between state documents.
     *
     * @param job       {@code job.json} content
     * @param datafeed  {@code datafeed.json} content, or null if the job has no datafeed
     * @param snapshot  {@code snapshot.json} content
     */
    public record Plan(
        String jobId,
        String snapshotId,
        boolean usesCategorization,
        BytesReference manifest,
        BytesReference job,
        @Nullable BytesReference datafeed,
        BytesReference snapshot,
        List<String> modelStateDocIds,
        List<String> categorizerStateDocIds,
        Map<String, StatePos> categorizerPositions
    ) {}

    private record StateEntry(String docId, String entryName) {}

    private final Plan plan;
    private final ZipEntrySink sink;
    private final StateReader stateReader;
    private final SnapshotIdReader snapshotIdReader;
    private final Iterator<StateEntry> stateEntries;
    private final Map<String, String> checksums = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, BytesReference> staticContent = new LinkedHashMap<>();
    private final Iterator<Map.Entry<String, BytesReference>> staticEntries;
    private final JobExportProbe probe;

    public JobExportStreamer(Plan plan, ZipEntrySink sink, StateReader stateReader, SnapshotIdReader snapshotIdReader, JobExportProbe probe) {
        this.probe = probe;
        this.plan = Objects.requireNonNull(plan);
        this.sink = Objects.requireNonNull(sink);
        this.stateReader = Objects.requireNonNull(stateReader);
        this.snapshotIdReader = Objects.requireNonNull(snapshotIdReader);
        staticContent.put(JobExportManifest.MANIFEST_ENTRY, plan.manifest());
        staticContent.put(JobExportManifest.jobEntry(plan.jobId(), "job.json"), plan.job());
        if (plan.datafeed() != null) {
            staticContent.put(JobExportManifest.jobEntry(plan.jobId(), "datafeed.json"), plan.datafeed());
        }
        staticContent.put(JobExportManifest.jobEntry(plan.jobId(), "snapshot.json"), plan.snapshot());
        List<StateEntry> states = new ArrayList<>();
        for (int i = 0; i < plan.modelStateDocIds().size(); i++) {
            String entry = JobExportManifest.jobEntry(plan.jobId(), JobExportManifest.modelStateEntry(i + 1));
            states.add(new StateEntry(plan.modelStateDocIds().get(i), entry));
        }
        for (int i = 0; i < plan.categorizerStateDocIds().size(); i++) {
            String entry = JobExportManifest.jobEntry(plan.jobId(), JobExportManifest.categorizerStateEntry(i + 1));
            states.add(new StateEntry(plan.categorizerStateDocIds().get(i), entry));
        }
        this.staticEntries = staticContent.entrySet().iterator();
        this.stateEntries = states.iterator();
    }

    public void start() {
        next();
    }

    private void next() {
        if (staticEntries.hasNext()) {
            Map.Entry<String, BytesReference> entry = staticEntries.next();
            write(entry.getKey(), entry.getValue(), this::next);
        } else if (stateEntries.hasNext()) {
            readState(stateEntries.next(), true);
        } else {
            finish();
        }
    }

    private void readState(StateEntry entry, boolean pinned) {
        ActionListener<BytesReference> onRead = ActionListener.wrap(content -> {
            if (content == null) {
                truncate("state document [" + entry.docId() + "] no longer exists");
            } else {
                write(entry.entryName(), content, this::next);
            }
        }, e -> {
            if (e instanceof StateReplacedException && probe.oracle()) {
                probe.pinViolated(entry.docId());
                readState(entry, false);
            } else {
                truncate("state document [" + entry.docId() + "] could not be read: " + e.getMessage());
            }
        });
        StatePos position = pinned ? plan.categorizerPositions().get(entry.docId()) : null;
        if (position == null) {
            stateReader.read(entry.docId(), onRead);
        } else {
            stateReader.readAt(entry.docId(), position, onRead);
        }
    }

    private void finish() {
        if (plan.usesCategorization() == false) {
            writeChecksumsAndClose();
            return;
        }
        // The categorizer state has no snapshot ID in its document ID. A persist during the export replaces it.
        snapshotIdReader.currentSnapshotId(ActionListener.wrap(current -> {
            if (plan.snapshotId().equals(current)) {
                writeChecksumsAndClose();
            } else {
                truncate("the current snapshot changed from [" + plan.snapshotId() + "] to [" + current + "]");
            }
        }, e -> truncate("the current snapshot could not be read: " + e.getMessage())));
    }

    private void writeChecksumsAndClose() {
        try {
            write(JobExportManifest.CHECKSUMS_ENTRY, checksumsJson(), () -> {});
        } catch (IOException e) {
            truncate("checksums could not be written: " + e.getMessage());
            return;
        }
        probe.streamEnd("complete");
        sink.close();
    }

    private BytesReference checksumsJson() throws IOException {
        try (XContentBuilder builder = JsonXContent.contentBuilder()) {
            builder.startObject().field("algorithm", "SHA-256").field("checksums", checksums).endObject();
            return BytesReference.bytes(builder);
        }
    }

    private void write(String entryName, BytesReference content, Runnable afterSent) {
        // The checksum of checksums.json itself is not recorded.
        if (JobExportManifest.CHECKSUMS_ENTRY.equals(entryName) == false) {
            checksums.put(entryName, sha256Hex(content));
        }
        sink.write(entryName, content, afterSent::run);
    }

    private void truncate(String reason) {
        logger.warn("Export of job [{}] snapshot [{}] ended without checksums.json because {}", plan.jobId(), plan.snapshotId(), reason);
        probe.streamEnd("truncated");
        sink.close();
    }

    private static String sha256Hex(BytesReference content) {
        MessageDigest digest = MessageDigests.sha256();
        try {
            content.writeTo(new OutputStream() {
                @Override
                public void write(int b) {
                    digest.update((byte) b);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    digest.update(b, off, len);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return MessageDigests.toHexString(digest.digest());
    }
}
