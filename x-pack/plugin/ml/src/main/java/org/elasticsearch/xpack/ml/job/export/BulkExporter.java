/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.BlobStore;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.xpack.core.action.util.QueryPage;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse.JobResult;
import org.elasticsearch.xpack.core.ml.action.ExportJobsAction;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.ml.job.JobManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * Exports the selected jobs one after the other, each to its own directory of the named export. The jobs are independent. A job that
 * fails or is cancelled leaves no directory. The calls block, so this runs on a thread that may block.
 */
public final class BulkExporter {

    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    private final ExportPlanner planner;
    private final JobManager jobManager;

    public BulkExporter(ExportPlanner planner, JobManager jobManager) {
        this.planner = planner;
        this.jobManager = jobManager;
    }

    public BulkJobsResponse run(CancellableTask task, ExportJobsAction.Request request, BlobStore store, BlobPath root) {
        PlainActionFuture<QueryPage<Job>> expanded = new PlainActionFuture<>();
        jobManager.expandJobs(String.join(",", request.jobIds()), false, expanded);
        Set<String> jobIds = new LinkedHashSet<>();
        expanded.actionGet().results().forEach(job -> jobIds.add(job.getId()));

        List<JobResult> results = new ArrayList<>();
        for (String jobId : jobIds) {
            if (task.isCancelled()) {
                results.add(new JobResult(jobId, null, BulkJobsResponse.NOT_STARTED, null, null, Map.of()));
            } else {
                results.add(exportOne(task, request, store, root, jobId));
            }
        }
        return new BulkJobsResponse(request.name(), request.dryRun(), results, List.of());
    }

    private JobResult exportOne(CancellableTask task, ExportJobsAction.Request request, BlobStore store, BlobPath root, String jobId) {
        try {
            PlainActionFuture<JobExportStreamer.Plan> planned = new PlainActionFuture<>();
            planner.plan(jobId, null, planned);
            JobExportStreamer.Plan plan = planned.actionGet();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("snapshot_id", plan.snapshotId());
            details.put("model_state_docs", plan.modelStateDocIds().size());
            details.put("categorizer_state_docs", plan.categorizerStateDocIds().size());
            if (request.dryRun()) {
                return new JobResult(jobId, null, BulkJobsResponse.VALID, null, null, details);
            }
            stream(task, store, root, jobId, plan);
            return new JobResult(jobId, null, BulkJobsResponse.COMPLETED, null, null, details);
        } catch (TaskCancelledException e) {
            deleteDirectory(store, root, jobId);
            return new JobResult(jobId, null, BulkJobsResponse.CANCELLED, null, null, Map.of());
        } catch (Exception e) {
            deleteDirectory(store, root, jobId);
            return new JobResult(jobId, null, BulkJobsResponse.FAILED, "export_failed", e.getMessage(), Map.of());
        }
    }

    /** Writes the job directory. Returns when the marker is written, or throws when the streamer ended without it. */
    private void stream(CancellableTask task, BlobStore store, BlobPath root, String jobId, JobExportStreamer.Plan plan) throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        BlobEntrySink blobs = new BlobEntrySink(store, root, PURPOSE, jobId, closed::countDown);
        ZipEntrySink sink = new ZipEntrySink() {
            @Override
            public void write(String entryName, BytesReference content, Releasable onSent) {
                if (task.isCancelled()) {
                    throw new TaskCancelledException("the export was cancelled");
                }
                blobs.write(entryName, content, onSent);
            }

            @Override
            public void close() {
                blobs.close();
            }
        };
        try {
            new JobExportStreamer(plan, sink, planner.stateAccess(), planner.snapshotIdReader(plan.jobId())).start();
        } catch (TaskCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("cannot write the job directory. " + e.getMessage(), e);
        }
        closed.await();
        if (blobs.complete() == false) {
            if (task.isCancelled()) {
                throw new TaskCancelledException("the export was cancelled");
            }
            throw new IOException("the export of [" + jobId + "] ended without checksums.json");
        }
    }

    private static void deleteDirectory(BlobStore store, BlobPath root, String jobId) {
        try {
            store.blobContainer(root.add("jobs").add(jobId)).delete(PURPOSE);
        } catch (IOException | RuntimeException e) {
            // a directory without checksums.json is a partial export, which the janitor of the named export lifecycle removes
        }
    }
}
