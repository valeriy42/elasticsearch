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
import org.elasticsearch.core.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Imports the jobs of an export from a snapshot repository. */
public class ImportJobsAction extends ActionType<BulkJobsResponse> {

    public static final ImportJobsAction INSTANCE = new ImportJobsAction();
    public static final String NAME = "cluster:admin/xpack/ml/job/import_bulk";

    private ImportJobsAction() {
        super(NAME);
    }

    public static class Request extends BulkJobsRequest {

        private final List<String> jobIds;
        private final Map<String, String> idMap;
        @Nullable
        private final String prefix;
        @Nullable
        private final String suffix;

        public Request(
            String repository,
            String name,
            List<String> jobIds,
            Map<String, String> idMap,
            @Nullable String prefix,
            @Nullable String suffix,
            boolean dryRun
        ) {
            super(repository, name, dryRun);
            this.jobIds = jobIds;
            this.idMap = idMap;
            this.prefix = prefix;
            this.suffix = suffix;
        }

        public Request(StreamInput in) throws IOException {
            super(in);
            jobIds = in.readStringCollectionAsList();
            idMap = in.readMap(StreamInput::readString);
            prefix = in.readOptionalString();
            suffix = in.readOptionalString();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            super.writeTo(out);
            out.writeStringCollection(jobIds);
            out.writeMap(idMap, StreamOutput::writeString);
            out.writeOptionalString(prefix);
            out.writeOptionalString(suffix);
        }

        /** Source job IDs or wildcard patterns to import. Empty means every job of the export. A retry names the jobs that failed. */
        public List<String> jobIds() {
            return jobIds;
        }

        /** Source job ID to target job ID. It wins over the prefix and the suffix. */
        public Map<String, String> idMap() {
            return idMap;
        }

        /** The target ID of a job that is not in the map: prefix, source ID, suffix. */
        public String targetJobId(String sourceJobId) {
            String mapped = idMap.get(sourceJobId);
            return mapped != null ? mapped : (prefix == null ? "" : prefix) + sourceJobId + (suffix == null ? "" : suffix);
        }
    }
}
