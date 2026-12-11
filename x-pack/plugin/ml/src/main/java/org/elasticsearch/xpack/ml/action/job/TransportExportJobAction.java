/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.action.job;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.HandledTransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xpack.core.ml.action.ExportJobAction;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.export.ChunkedZipSink;
import org.elasticsearch.xpack.ml.job.export.ExportPlanner;
import org.elasticsearch.xpack.ml.job.export.JobExportStateAccess;
import org.elasticsearch.xpack.ml.job.export.JobExportStreamer;
import org.elasticsearch.xpack.ml.job.persistence.JobResultsProvider;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

/** Runs every check that can fail before the first byte, then returns a response that streams the bundle. */
public class TransportExportJobAction extends HandledTransportAction<ExportJobAction.Request, ExportJobAction.Response> {

    private final ExportPlanner planner;

    @Inject
    public TransportExportJobAction(
        TransportService transportService,
        ActionFilters actionFilters,
        ClusterService clusterService,
        Client client,
        JobManager jobManager,
        JobResultsProvider jobResultsProvider,
        DatafeedConfigProvider datafeedConfigProvider,
        MlControllerHolder mlControllerHolder
    ) {
        super(ExportJobAction.NAME, transportService, actionFilters, ExportJobAction.Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.planner = new ExportPlanner(
            clusterService,
            jobManager,
            jobResultsProvider,
            datafeedConfigProvider,
            new JobExportStateAccess(client),
            mlControllerHolder
        );
    }

    @Override
    protected void doExecute(Task task, ExportJobAction.Request request, ActionListener<ExportJobAction.Response> listener) {
        planner.plan(request.getJobId(), request.getSnapshotId(), listener.delegateFailureAndWrap((l, plan) -> {
            l.onResponse(
                new ExportJobAction.Response(
                    request.getJobId() + "-export",
                    zip -> new JobExportStreamer(
                        plan,
                        new ChunkedZipSink(zip),
                        planner.stateAccess(),
                        planner.snapshotIdReader(request.getJobId())
                    ).start()
                )
            );
        }));
    }
}
