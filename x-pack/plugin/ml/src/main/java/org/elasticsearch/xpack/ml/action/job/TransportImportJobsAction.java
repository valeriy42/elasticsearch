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
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.index.analysis.AnalysisRegistry;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.NamedXContentRegistry;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse;
import org.elasticsearch.xpack.core.ml.action.ImportJobsAction;
import org.elasticsearch.xpack.ml.MachineLearning;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.imports.BulkImporter;
import org.elasticsearch.xpack.ml.job.imports.ClientImportTarget;
import org.elasticsearch.xpack.ml.job.imports.ImportDryRun;
import org.elasticsearch.xpack.ml.job.imports.ImportTiming;
import org.elasticsearch.xpack.ml.job.imports.JobImporter;
import org.elasticsearch.xpack.ml.job.persistence.JobConfigProvider;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

/** Runs the import of all selected jobs in one cancellable task on a thread that may block. */
public class TransportImportJobsAction extends HandledTransportAction<ImportJobsAction.Request, BulkJobsResponse> {

    private final ThreadPool threadPool;
    private final RepositoriesService repositoriesService;
    private final BulkImporter importer;

    @Inject
    public TransportImportJobsAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ThreadPool threadPool,
        RepositoriesService repositoriesService,
        ClusterService clusterService,
        Client client,
        JobManager jobManager,
        JobConfigProvider jobConfigProvider,
        DatafeedConfigProvider datafeedConfigProvider,
        AnalysisRegistry analysisRegistry,
        MlControllerHolder mlControllerHolder,
        IndexNameExpressionResolver indexNameExpressionResolver,
        NamedXContentRegistry xContentRegistry
    ) {
        super(ImportJobsAction.NAME, transportService, actionFilters, ImportJobsAction.Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.threadPool = threadPool;
        this.repositoriesService = repositoriesService;
        var target = new ClientImportTarget(
            client,
            clusterService,
            mlControllerHolder,
            indexNameExpressionResolver,
            xContentRegistry,
            transportService.getRemoteClusterService()
        );
        this.importer = new BulkImporter(
            jobConfigProvider,
            datafeedConfigProvider,
            new JobImporter(ImportTiming.wrap(target)),
            new ImportDryRun(target, jobManager, analysisRegistry, clusterService, xContentRegistry)
        );
    }

    @Override
    protected void doExecute(Task task, ImportJobsAction.Request request, ActionListener<BulkJobsResponse> listener) {
        threadPool.executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(ActionRunnable.supply(listener, () -> {
            var repository = BundleRepository.of(repositoriesService, request.repository());
            BlobPath root = repository.basePath().add("ml-bundles").add(request.name());
            return importer.run((CancellableTask) task, request, repository.blobStore(), root);
        }));
    }
}
