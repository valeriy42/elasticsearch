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
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse;
import org.elasticsearch.xpack.core.ml.action.ExportJobsAction;
import org.elasticsearch.xpack.ml.MachineLearning;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.export.BulkExporter;
import org.elasticsearch.xpack.ml.job.export.ExportPlanner;
import org.elasticsearch.xpack.ml.job.export.JobExportStateAccess;
import org.elasticsearch.xpack.ml.job.persistence.JobResultsProvider;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

/** Runs the export of all selected jobs in one cancellable task on a thread that may block. */
public class TransportExportJobsAction extends HandledTransportAction<ExportJobsAction.Request, BulkJobsResponse> {

    private final ThreadPool threadPool;
    private final RepositoriesService repositoriesService;
    private final BulkExporter exporter;

    @Inject
    public TransportExportJobsAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ThreadPool threadPool,
        RepositoriesService repositoriesService,
        ClusterService clusterService,
        Client client,
        JobManager jobManager,
        JobResultsProvider jobResultsProvider,
        DatafeedConfigProvider datafeedConfigProvider,
        MlControllerHolder mlControllerHolder
    ) {
        super(ExportJobsAction.NAME, transportService, actionFilters, ExportJobsAction.Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.threadPool = threadPool;
        this.repositoriesService = repositoriesService;
        ExportPlanner planner = new ExportPlanner(
            clusterService,
            jobManager,
            jobResultsProvider,
            datafeedConfigProvider,
            new JobExportStateAccess(client),
            mlControllerHolder
        );
        this.exporter = new BulkExporter(planner, jobManager);
    }

    @Override
    protected void doExecute(Task task, ExportJobsAction.Request request, ActionListener<BulkJobsResponse> listener) {
        threadPool.executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(ActionRunnable.supply(listener, () -> {
            var repository = BundleRepository.of(repositoriesService, request.repository());
            BlobPath root = repository.basePath().add("ml-bundles").add(request.name());
            return exporter.run((CancellableTask) task, request, repository.blobStore(), root);
        }));
    }
}
