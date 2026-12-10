/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.action.job;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionRunnable;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.HandledTransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.ParentTaskAssigningClient;
import org.elasticsearch.cluster.metadata.IndexNameExpressionResolver;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.core.IOUtils;
import org.elasticsearch.features.FeatureService;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.NamedXContentRegistry;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.ml.MachineLearning;
import org.elasticsearch.xpack.ml.MachineLearningFeatures;
import org.elasticsearch.xpack.ml.job.imports.BundleReader;
import org.elasticsearch.xpack.ml.job.imports.ClientImportTarget;
import org.elasticsearch.xpack.ml.job.imports.ImportFailure;
import org.elasticsearch.xpack.ml.job.imports.JobImporter;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

/** Runs the import on a utility thread. The import blocks on the request body and on the writes. */
public class TransportImportJobAction extends HandledTransportAction<ImportJobAction.Request, ImportJobAction.Response> {

    private final ThreadPool threadPool;
    private final ClusterService clusterService;
    private final FeatureService featureService;
    private final Client client;
    private final MlControllerHolder mlControllerHolder;
    private final IndexNameExpressionResolver indexNameExpressionResolver;
    private final NamedXContentRegistry xContentRegistry;
    private final TransportService transportService;

    @Inject
    public TransportImportJobAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ThreadPool threadPool,
        ClusterService clusterService,
        Client client,
        MlControllerHolder mlControllerHolder,
        IndexNameExpressionResolver indexNameExpressionResolver,
        NamedXContentRegistry xContentRegistry,
        FeatureService featureService
    ) {
        super(ImportJobAction.NAME, transportService, actionFilters, ImportJobAction.Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.threadPool = threadPool;
        this.clusterService = clusterService;
        this.featureService = featureService;
        this.client = client;
        this.mlControllerHolder = mlControllerHolder;
        this.indexNameExpressionResolver = indexNameExpressionResolver;
        this.xContentRegistry = xContentRegistry;
        this.transportService = transportService;
    }

    @Override
    protected void doExecute(Task task, ImportJobAction.Request request, ActionListener<ImportJobAction.Response> listener) {
        if (featureService.clusterHasFeature(clusterService.state(), MachineLearningFeatures.JOB_IMPORT_BLOCK) == false) {
            IOUtils.closeWhileHandlingException(request.getBundle());
            listener.onFailure(
                new ImportFailure("cluster_upgrading", RestStatus.CONFLICT, "not every node supports job import yet. Finish the upgrade.")
            );
            return;
        }
        // The task ID is the lease. Sub-requests of the import are children of the task, so a cancel reaches them.
        TaskId lease = new TaskId(clusterService.localNode().getId(), task.getId());
        JobImporter importer = new JobImporter(
            new ClientImportTarget(
                new ParentTaskAssigningClient(client, lease),
                lease,
                clusterService,
                mlControllerHolder,
                indexNameExpressionResolver,
                xContentRegistry,
                transportService.getRemoteClusterService()
            )
        );
        threadPool.executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(ActionRunnable.supply(listener, () -> {
            try {
                return importer.run(new BundleReader(request.getBundle()), request.getTargetJobId(), lease);
            } finally {
                IOUtils.closeWhileHandlingException(request.getBundle());
            }
        }));
    }
}
