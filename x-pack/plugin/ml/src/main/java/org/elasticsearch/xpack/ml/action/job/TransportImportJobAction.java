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
import org.elasticsearch.cluster.metadata.IndexNameExpressionResolver;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.core.IOUtils;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.NamedXContentRegistry;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.ml.MachineLearning;
import org.elasticsearch.xpack.ml.job.imports.ClientImportTarget;
import org.elasticsearch.xpack.ml.job.imports.JobImporter;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

/** Runs the import on a utility thread. The import blocks on the request body and on the writes. */
public class TransportImportJobAction extends HandledTransportAction<ImportJobAction.Request, ImportJobAction.Response> {

    private final ThreadPool threadPool;
    private final JobImporter importer;

    @Inject
    public TransportImportJobAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ThreadPool threadPool,
        ClusterService clusterService,
        Client client,
        MlControllerHolder mlControllerHolder,
        IndexNameExpressionResolver indexNameExpressionResolver,
        NamedXContentRegistry xContentRegistry
    ) {
        super(ImportJobAction.NAME, transportService, actionFilters, ImportJobAction.Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.threadPool = threadPool;
        this.importer = new JobImporter(
            new ClientImportTarget(
                client,
                clusterService,
                mlControllerHolder,
                indexNameExpressionResolver,
                xContentRegistry,
                transportService.getRemoteClusterService()
            )
        );
    }

    @Override
    protected void doExecute(Task task, ImportJobAction.Request request, ActionListener<ImportJobAction.Response> listener) {
        threadPool.executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(ActionRunnable.supply(listener, () -> {
            try {
                return importer.run(request.getBundle(), request.getTargetJobId());
            } finally {
                IOUtils.closeWhileHandlingException(request.getBundle());
            }
        }));
    }
}
