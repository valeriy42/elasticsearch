/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.core.ml.action;

import org.elasticsearch.action.ActionType;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;

import java.io.IOException;
import java.util.List;

/** Exports the jobs that match name patterns and job groups, one bundle directory per job, to a snapshot repository. */
public class ExportJobsAction extends ActionType<BulkJobsResponse> {

    public static final ExportJobsAction INSTANCE = new ExportJobsAction();
    public static final String NAME = "cluster:admin/xpack/ml/job/export_bulk";

    private ExportJobsAction() {
        super(NAME);
    }

    public static class Request extends BulkJobsRequest {

        private final List<String> jobIds;

        public Request(String repository, String name, List<String> jobIds, boolean dryRun) {
            super(repository, name, dryRun);
            this.jobIds = jobIds;
        }

        public Request(StreamInput in) throws IOException {
            super(in);
            jobIds = in.readStringCollectionAsList();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            super.writeTo(out);
            out.writeStringCollection(jobIds);
        }

        /** Job IDs, wildcard patterns and group names, resolved on the source cluster. */
        public List<String> jobIds() {
            return jobIds;
        }
    }
}
