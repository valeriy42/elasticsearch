/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.rest.job;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.cluster.node.DiscoveryNodes;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xpack.ml.MachineLearning;
import org.elasticsearch.xpack.ml.job.imports.ImportLeaseJanitor;

import java.util.List;
import java.util.function.Supplier;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/** POC trigger for the import lease janitor, so a spike can run it on demand. Production runs it from a scheduler. */
@ServerlessScope(Scope.INTERNAL)
public class RestImportLeaseSweepAction extends BaseRestHandler {

    private final Supplier<DiscoveryNodes> nodes;

    public RestImportLeaseSweepAction(Supplier<DiscoveryNodes> nodes) {
        this.nodes = nodes;
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(POST, BASE_PATH + "anomaly_detectors/_import_lease_sweep"));
    }

    @Override
    public String getName() {
        return "ml_import_lease_sweep_action";
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest request, NodeClient client) {
        boolean delete = request.paramAsBoolean("delete", false);
        return channel -> client.threadPool().executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(() -> {
            try (XContentBuilder builder = channel.newBuilder()) {
                var janitor = new ImportLeaseJanitor(client, nodes);
                long start = System.nanoTime();
                List<ImportLeaseJanitor.Lease> leases = janitor.leases();
                long listNanos = System.nanoTime() - start;
                builder.startObject().field("list_millis", listNanos / 1_000_000.0).field("leases", leases.size());
                builder.startArray("verdicts");
                long staleCount = 0;
                for (var lease : leases) {
                    var verdict = janitor.check(lease);
                    if (verdict.stale()) {
                        staleCount++;
                        if (delete) {
                            janitor.delete(lease);
                        }
                    }
                    builder.startObject()
                        .field("job_id", lease.jobId())
                        .field("task_id", lease.taskId().toString())
                        .field("stale", verdict.stale())
                        .field("reason", verdict.reason())
                        .field("lookup_millis", verdict.lookupNanos() / 1_000_000.0)
                        .endObject();
                }
                builder.endArray();
                builder.field("stale", staleCount).field("deleted", delete ? staleCount : 0);
                builder.field("total_millis", (System.nanoTime() - start) / 1_000_000.0).endObject();
                channel.sendResponse(new RestResponse(RestStatus.OK, builder));
            } catch (Exception e) {
                try {
                    channel.sendResponse(new RestResponse(channel, e));
                } catch (Exception inner) {
                    throw new IllegalStateException(inner);
                }
            }
        });
    }
}
