/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.rest.job;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.common.bytes.ReleasableBytesReference;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestChannel;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.ml.job.imports.ChunkedBodyInputStream;
import org.elasticsearch.xpack.ml.job.imports.ImportFailure;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/**
 * Reads a job bundle from the request body as a stream and imports it. Internal, and registered only when the export feature flag is on.
 */
@ServerlessScope(Scope.INTERNAL)
public class RestImportJobAction extends BaseRestHandler {

    static final String TARGET_JOB_ID = "target_job_id";
    static final String REMOVE_REMOTE_CLUSTER_PREFIX = "remove_remote_cluster_prefix";
    private static final long CHUNK_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(5);

    @Override
    public List<Route> routes() {
        return List.of(new Route(POST, BASE_PATH + "anomaly_detectors/_import"));
    }

    @Override
    public String getName() {
        return "ml_import_job_action";
    }

    @Override
    public boolean supportsContentStream() {
        return true;
    }

    @Override
    public boolean mediaTypesValid(RestRequest request) {
        var contentType = request.getParsedContentType();
        return contentType != null
            && Set.of("application/zip", "application/octet-stream").contains(contentType.mediaTypeWithoutParameters());
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest request, NodeClient client) {
        String targetJobId = request.param(TARGET_JOB_ID);
        boolean prefixRequested = request.hasParam(REMOVE_REMOTE_CLUSTER_PREFIX);
        request.param(REMOVE_REMOTE_CLUSTER_PREFIX);
        return new ImportChunkHandler(request, client, targetJobId, prefixRequested);
    }

    static final class ImportChunkHandler implements BaseRestHandler.RequestBodyChunkConsumer {

        private final RestRequest request;
        private final NodeClient client;
        private final String targetJobId;
        private final boolean prefixRequested;
        private final ChunkedBodyInputStream body;

        ImportChunkHandler(RestRequest request, NodeClient client, String targetJobId, boolean prefixRequested) {
            this.request = request;
            this.client = client;
            this.targetJobId = targetJobId;
            this.prefixRequested = prefixRequested;
            this.body = new ChunkedBodyInputStream(() -> request.contentStream().next(), CHUNK_TIMEOUT_MILLIS);
        }

        @Override
        public void accept(RestChannel channel) {
            if (prefixRequested) {
                body.close();
                new RestToXContentListener<ImportJobAction.Response>(channel).onFailure(
                    new ImportFailure(
                        "remote_prefix_unsupported",
                        RestStatus.BAD_REQUEST,
                        "remove_remote_cluster_prefix is not supported in this version."
                    )
                );
                return;
            }
            client.execute(ImportJobAction.INSTANCE, new ImportJobAction.Request(targetJobId, body), new RestToXContentListener<>(channel));
            if (request.isStreamedContent()) {
                request.contentStream().next();
            } else {
                // An interceptor aggregated the body. The request releases it after accept, so the stream holds its own reference.
                ReleasableBytesReference content = request.content();
                content.mustIncRef();
                body.offer(content, true);
            }
        }

        @Override
        public void handleChunk(RestChannel channel, ReleasableBytesReference chunk, boolean isLast) {
            body.offer(chunk, isLast);
        }

        @Override
        public void streamClose() {
            body.streamEnded();
        }
    }
}
