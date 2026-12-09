/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.core.ml.action;

import org.elasticsearch.action.ActionRequestValidationException;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.action.UntypedActionRequest;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.ChunkedZipResponse;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshotField;
import org.elasticsearch.xpack.core.ml.utils.ExceptionsHelper;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Exports one anomaly detection job and its model state as a streamed zip bundle.
 */
public class ExportJobAction extends ActionType<ExportJobAction.Response> {

    public static final ExportJobAction INSTANCE = new ExportJobAction();
    public static final String NAME = "cluster:admin/xpack/ml/job/export";

    private ExportJobAction() {
        super(NAME);
    }

    public static class Request extends UntypedActionRequest {

        private final String jobId;
        @Nullable
        private final String snapshotId;

        public Request(StreamInput in) throws IOException {
            super(in);
            jobId = in.readString();
            snapshotId = in.readOptionalString();
        }

        public Request(String jobId, @Nullable String snapshotId) {
            this.jobId = ExceptionsHelper.requireNonNull(jobId, Job.ID.getPreferredName());
            this.snapshotId = snapshotId;
        }

        public String getJobId() {
            return jobId;
        }

        /** The requested snapshot ID, or null for the job's current snapshot. */
        @Nullable
        public String getSnapshotId() {
            return snapshotId;
        }

        @Override
        public ActionRequestValidationException validate() {
            return null;
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            super.writeTo(out);
            out.writeString(jobId);
            out.writeOptionalString(snapshotId);
        }

        @Override
        public String toString() {
            return "export_job[" + jobId + "," + ModelSnapshotField.SNAPSHOT_ID.getPreferredName() + "=" + snapshotId + "]";
        }
    }

    /**
     * A checked export, ready to stream. It exists only on the node that ran the action and cannot be sent over the wire.
     * The streamer must call {@link ChunkedZipResponse#close()} when it finishes.
     */
    public static class Response extends ActionResponse {

        private final String filename;
        private final Consumer<ChunkedZipResponse> streamer;

        public Response(String filename, Consumer<ChunkedZipResponse> streamer) {
            this.filename = Objects.requireNonNull(filename);
            this.streamer = Objects.requireNonNull(streamer);
        }

        public String getFilename() {
            return filename;
        }

        public void streamTo(ChunkedZipResponse zipResponse) {
            streamer.accept(zipResponse);
        }

        @Override
        public void writeTo(StreamOutput out) {
            throw new UnsupportedOperationException("the export response is local to the coordinating node");
        }
    }
}
