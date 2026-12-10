/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.admin.cluster.node.tasks.list.ListTasksRequest;
import org.elasticsearch.action.admin.cluster.node.tasks.list.ListTasksResponse;
import org.elasticsearch.action.admin.cluster.node.tasks.list.TransportListTasksAction;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.cluster.node.DiscoveryNodes;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.tasks.TaskInfo;
import org.elasticsearch.xpack.core.ml.action.DeleteJobAction;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.core.ml.job.config.Blocked;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.utils.ExceptionsHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/**
 * Finds jobs whose import lease is stale (decision Q24) and deletes them. A lease is the `import` block of the job with the ID of the
 * import task. It is stale when its node left the cluster, when that node does not know the task, or when the task there is another
 * one (task IDs restart at 1 when a node restarts and the node ID stays). The calls block: run this on a utility thread.
 */
public final class ImportLeaseJanitor {

    public record Lease(String jobId, TaskId taskId, long createTimeMillis) {}

    public record Verdict(Lease lease, boolean stale, String reason, long lookupNanos) {}

    private static final String LOOKUP_FAILED = "lookup_failed";

    private final Client client;
    private final Supplier<DiscoveryNodes> nodes;

    public ImportLeaseJanitor(Client client, Supplier<DiscoveryNodes> nodes) {
        this.client = client;
        this.nodes = nodes;
    }

    /** All leases, with one search that filters on the block reason, so no job is read that has no lease. */
    public List<Lease> leases() {
        SearchSourceBuilder source = new SearchSourceBuilder().size(10_000)
            .query(
                QueryBuilders.boolQuery()
                    .filter(QueryBuilders.termQuery(Job.JOB_TYPE.getPreferredName(), Job.ANOMALY_DETECTOR_JOB_TYPE))
                    .filter(QueryBuilders.termQuery("blocked.reason", Blocked.Reason.IMPORT.toString()))
            );
        PlainActionFuture<SearchResponse> done = new PlainActionFuture<>();
        executeAsyncWithOrigin(
            client.threadPool().getThreadContext(),
            ML_ORIGIN,
            new SearchRequest(".ml-config").source(source),
            ActionListener.<SearchResponse>wrap(r -> {
                r.mustIncRef(); // the future outlives the listener call
                done.onResponse(r);
            }, done::onFailure),
            client::search
        );
        SearchResponse response = done.actionGet();
        try {
            List<Lease> leases = new ArrayList<>();
            for (SearchHit hit : response.getHits().getHits()) {
                Map<String, Object> job = hit.getSourceAsMap();
                @SuppressWarnings("unchecked")
                Map<String, Object> blocked = (Map<String, Object>) job.get("blocked");
                leases.add(
                    new Lease(
                        (String) job.get("job_id"),
                        new TaskId((String) blocked.get("task_id")),
                        ((Number) job.get("create_time")).longValue()
                    )
                );
            }
            return leases;
        } finally {
            response.decRef();
        }
    }

    public Verdict check(Lease lease) {
        long start = System.nanoTime();
        String reason = staleReason(lease);
        boolean stale = reason != null && reason.startsWith(LOOKUP_FAILED) == false;
        return new Verdict(lease, stale, reason == null ? "import_task_running" : reason, System.nanoTime() - start);
    }

    /**
     * The reason the lease is stale, or null when its import is running. The lookup lists the import tasks of the owning node. A node
     * that does not answer is not evidence: get task maps a lost connection to "not found", which would delete the job of a live import.
     */
    private String staleReason(Lease lease) {
        if (nodes.get().nodeExists(lease.taskId().getNodeId()) == false) {
            return "node_left_cluster";
        }
        ListTasksRequest request = new ListTasksRequest().setNodes(lease.taskId().getNodeId()).setActions(ImportJobAction.NAME);
        request.setTimeout(TimeValue.timeValueSeconds(10));
        PlainActionFuture<ListTasksResponse> done = new PlainActionFuture<>();
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportListTasksAction.TYPE, request, done);
        ListTasksResponse response;
        try {
            response = done.actionGet();
        } catch (Exception e) {
            return LOOKUP_FAILED + " " + ExceptionsHelper.unwrapCause(e).getClass().getSimpleName();
        }
        if (response.getNodeFailures().isEmpty() == false || response.getTaskFailures().isEmpty() == false) {
            return LOOKUP_FAILED + " " + ExceptionsHelper.unwrapCause(response.getNodeFailures().get(0)).getClass().getSimpleName();
        }
        for (TaskInfo task : response.getTasks()) {
            if (task.taskId().equals(lease.taskId())) {
                // The task that holds a lease started before it put the job. A task that started later reused the ID after a restart.
                return task.startTime() > lease.createTimeMillis() ? "task_started_after_lease" : null;
            }
        }
        return "no_import_task_with_this_id_on_node";
    }

    /** Deletes the job of a stale lease. Delete job removes the datafeed, the lease and the documents of the job. */
    public void delete(Lease lease) {
        DeleteJobAction.Request request = new DeleteJobAction.Request(lease.jobId());
        request.setForce(true);
        client.execute(DeleteJobAction.INSTANCE, request).actionGet();
    }
}
