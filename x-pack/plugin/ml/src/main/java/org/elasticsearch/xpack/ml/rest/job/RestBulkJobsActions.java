/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.rest.job;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xpack.core.ml.action.BulkJobsRequest;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse;
import org.elasticsearch.xpack.core.ml.action.ExportJobsAction;
import org.elasticsearch.xpack.core.ml.action.ImportJobsAction;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/** The bulk export and import to a repository. The body names the repository, the export and the jobs. */
public final class RestBulkJobsActions {

    private RestBulkJobsActions() {}

    public abstract static class Bulk extends BaseRestHandler {
        protected RestChannelConsumer run(
            RestRequest restRequest,
            NodeClient client,
            ActionType<BulkJobsResponse> action,
            BulkJobsRequest request
        ) {
            if (restRequest.paramAsBoolean("wait_for_completion", true)) {
                return channel -> client.execute(action, request, new RestToXContentListener<>(channel));
            }
            request.setShouldStoreResult(true);
            Task task = client.executeAndReturnTask(action, request, ActionListener.noop());
            return channel -> {
                try (XContentBuilder builder = channel.newBuilder()) {
                    builder.startObject().field("task", client.getLocalNodeId() + ":" + task.getId()).endObject();
                    channel.sendResponse(new RestResponse(RestStatus.OK, builder));
                }
            };
        }
    }

    public static final class Export extends Bulk {
        @Override
        public List<Route> routes() {
            return List.of(new Route(POST, BASE_PATH + "anomaly_detectors/_export_bulk"));
        }

        @Override
        public String getName() {
            return "ml_export_bulk_jobs_action";
        }

        @Override
        protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) throws IOException {
            Map<String, Object> body = body(restRequest);
            var request = new ExportJobsAction.Request(
                (String) body.get("repository"),
                (String) body.get("name"),
                strings(body.get("job_ids")),
                Boolean.TRUE.equals(body.get("dry_run"))
            );
            return run(restRequest, client, ExportJobsAction.INSTANCE, request);
        }
    }

    public static final class Import extends Bulk {
        @Override
        public List<Route> routes() {
            return List.of(new Route(POST, BASE_PATH + "anomaly_detectors/_import_bulk"));
        }

        @Override
        public String getName() {
            return "ml_import_bulk_jobs_action";
        }

        @Override
        @SuppressWarnings("unchecked")
        protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) throws IOException {
            Map<String, Object> body = body(restRequest);
            var request = new ImportJobsAction.Request(
                (String) body.get("repository"),
                (String) body.get("name"),
                strings(body.get("job_ids")),
                body.get("id_map") == null ? Map.of() : (Map<String, String>) body.get("id_map"),
                (String) body.get("prefix"),
                (String) body.get("suffix"),
                Boolean.TRUE.equals(body.get("dry_run"))
            );
            return run(restRequest, client, ImportJobsAction.INSTANCE, request);
        }
    }

    private static Map<String, Object> body(RestRequest restRequest) throws IOException {
        try (XContentParser parser = restRequest.contentParser()) {
            return parser.map();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return value == null ? List.of() : (List<String>) value;
    }
}
