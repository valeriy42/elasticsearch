/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.rest.job;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.action.RestActionListener;
import org.elasticsearch.xpack.core.ml.action.PersistJobAction;
import org.elasticsearch.xpack.core.ml.job.config.Job;

import java.util.List;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/** POC test scaffolding for spike 8l3d: asks an open job to persist its state now. Evidence only, never merged. */
@ServerlessScope(Scope.INTERNAL)
public class RestPersistJobAction extends BaseRestHandler {

    @Override
    public List<Route> routes() {
        return List.of(new Route(POST, BASE_PATH + "anomaly_detectors/{" + Job.ID + "}/_persist"));
    }

    @Override
    public String getName() {
        return "ml_persist_job_action";
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        PersistJobAction.Request request = new PersistJobAction.Request(restRequest.param(Job.ID.getPreferredName()));
        return channel -> client.execute(PersistJobAction.INSTANCE, request, new RestActionListener<>(channel) {
            @Override
            protected void processResponse(PersistJobAction.Response response) {
                channel.sendResponse(new RestResponse(RestStatus.OK, "application/json", new BytesArray("{\"acknowledged\":true}")));
            }
        });
    }
}
