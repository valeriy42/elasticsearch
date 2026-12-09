/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.rest.job;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.ChunkedZipResponse;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.rest.action.RestActionListener;
import org.elasticsearch.xpack.core.ml.action.ExportJobAction;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshotField;

import java.util.List;

import static org.elasticsearch.rest.RestRequest.Method.GET;
import static org.elasticsearch.xpack.core.ml.job.config.Job.ID;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/** Streams a job bundle as a zip. Internal, and registered only when the export feature flag is on. */
@ServerlessScope(Scope.INTERNAL)
public class RestExportJobAction extends BaseRestHandler {

    @Override
    public List<Route> routes() {
        return List.of(new Route(GET, BASE_PATH + "anomaly_detectors/{" + ID + "}/_export"));
    }

    @Override
    public String getName() {
        return "ml_export_job_action";
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        ExportJobAction.Request request = new ExportJobAction.Request(
            restRequest.param(Job.ID.getPreferredName()),
            restRequest.param(ModelSnapshotField.SNAPSHOT_ID.getPreferredName())
        );
        return channel -> client.execute(ExportJobAction.INSTANCE, request, new RestActionListener<>(channel) {
            @Override
            protected void processResponse(ExportJobAction.Response response) {
                response.streamTo(new ChunkedZipResponse(response.getFilename(), channel, () -> {}));
            }
        });
    }
}
