/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.core.ml.action;

import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** One result per job. A retry sends the jobs whose status is not {@code completed}. */
public class BulkJobsResponse extends ActionResponse implements ToXContentObject {

    public static final String COMPLETED = "completed";
    public static final String CANCELLED = "cancelled";
    public static final String NOT_STARTED = "not_started";
    public static final String FAILED = "failed";
    /** A dry run job that passed every check that needs no write. */
    public static final String VALID = "valid";

    public record JobResult(
        String jobId,
        @Nullable String targetJobId,
        String status,
        @Nullable String check,
        @Nullable String error,
        Map<String, Object> details
    ) {}

    private final String name;
    private final boolean dryRun;
    private final List<JobResult> jobs;
    private final List<String> checksNotRun;

    public BulkJobsResponse(String name, boolean dryRun, List<JobResult> jobs, List<String> checksNotRun) {
        this.name = name;
        this.dryRun = dryRun;
        this.jobs = jobs;
        this.checksNotRun = checksNotRun;
    }

    public List<JobResult> jobs() {
        return jobs;
    }

    @Override
    public void writeTo(StreamOutput out) {
        throw new UnsupportedOperationException("the response is local to the coordinating node");
    }

    @Override
    public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject().field("name", name).field("dry_run", dryRun);
        for (String status : List.of(COMPLETED, VALID, CANCELLED, NOT_STARTED, FAILED)) {
            long count = jobs.stream().filter(j -> j.status().equals(status)).count();
            if (count > 0) {
                builder.field(status, count);
            }
        }
        if (checksNotRun.isEmpty() == false) {
            builder.field("checks_not_run", checksNotRun);
        }
        builder.startArray("jobs");
        for (JobResult job : jobs) {
            builder.startObject().field("job_id", job.jobId());
            if (job.targetJobId() != null) {
                builder.field("target_job_id", job.targetJobId());
            }
            builder.field("status", job.status());
            if (job.check() != null) {
                builder.field("check", job.check()).field("error", job.error());
            }
            builder.mapContents(job.details());
            builder.endObject();
        }
        return builder.endArray().endObject();
    }
}
