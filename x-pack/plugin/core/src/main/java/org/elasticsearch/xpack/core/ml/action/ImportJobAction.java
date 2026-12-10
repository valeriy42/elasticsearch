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
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Imports one anomaly detection job and its model state from a zip bundle that an export wrote.
 */
public class ImportJobAction extends ActionType<ImportJobAction.Response> {

    public static final ImportJobAction INSTANCE = new ImportJobAction();
    public static final String NAME = "cluster:admin/xpack/ml/job/import";

    private ImportJobAction() {
        super(NAME);
    }

    /** The bundle stream is read on the coordinating node only, so the request cannot be sent over the wire. */
    public static class Request extends UntypedActionRequest {

        @Nullable
        private final String targetJobId;
        private final InputStream bundle;

        public Request(StreamInput in) {
            throw new UnsupportedOperationException("the import request is local to the coordinating node");
        }

        public Request(@Nullable String targetJobId, InputStream bundle) {
            this.targetJobId = targetJobId;
            this.bundle = Objects.requireNonNull(bundle);
        }

        /** The job ID to create, or null to use the job ID of the bundle. */
        @Nullable
        public String getTargetJobId() {
            return targetJobId;
        }

        public InputStream getBundle() {
            return bundle;
        }

        @Override
        public ActionRequestValidationException validate() {
            return null;
        }

        @Override
        public void writeTo(StreamOutput out) {
            throw new UnsupportedOperationException("the import request is local to the coordinating node");
        }
    }

    public record Warning(String check, String message) {}

    public static class Response extends ActionResponse implements ToXContentObject {

        private final String jobId;
        @Nullable
        private final String datafeedId;
        @Nullable
        private final String snapshotId;
        private final boolean learnedState;
        private final List<String> groups;
        @Nullable
        private final String resumeFrom;
        @Nullable
        private final String stalenessWindow;
        private final Map<String, String> source;
        private final List<Warning> warnings;

        public Response(
            String jobId,
            @Nullable String datafeedId,
            @Nullable String snapshotId,
            boolean learnedState,
            List<String> groups,
            @Nullable String resumeFrom,
            @Nullable String stalenessWindow,
            Map<String, String> source,
            List<Warning> warnings
        ) {
            this.jobId = jobId;
            this.datafeedId = datafeedId;
            this.snapshotId = snapshotId;
            this.learnedState = learnedState;
            this.groups = groups;
            this.resumeFrom = resumeFrom;
            this.stalenessWindow = stalenessWindow;
            this.source = source;
            this.warnings = warnings;
        }

        public String getJobId() {
            return jobId;
        }

        @Nullable
        public String getDatafeedId() {
            return datafeedId;
        }

        public boolean hasLearnedState() {
            return learnedState;
        }

        @Nullable
        public String getSnapshotId() {
            return snapshotId;
        }

        public List<Warning> getWarnings() {
            return warnings;
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            builder.startObject();
            builder.field("job_id", jobId);
            builder.field("datafeed_id", datafeedId);
            builder.field("snapshot_id", snapshotId);
            builder.field("learned_state", learnedState);
            builder.field("groups", groups);
            builder.field("resume_from", resumeFrom);
            builder.field("staleness_window", stalenessWindow);
            builder.field("source", source);
            builder.startArray("warnings");
            for (Warning warning : warnings) {
                builder.startObject().field("check", warning.check()).field("message", warning.message()).endObject();
            }
            builder.endArray();
            return builder.endObject();
        }

        @Override
        public void writeTo(StreamOutput out) {
            throw new UnsupportedOperationException("the import response is local to the coordinating node");
        }
    }
}
