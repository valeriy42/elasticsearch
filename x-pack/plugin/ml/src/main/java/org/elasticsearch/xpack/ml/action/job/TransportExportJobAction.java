/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.action.job;

import org.elasticsearch.ResourceNotFoundException;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.HandledTransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.persistent.PersistentTasksCustomMetadata;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.MlTasks;
import org.elasticsearch.xpack.core.ml.action.ExportJobAction;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.config.JobState;
import org.elasticsearch.xpack.core.ml.job.messages.Messages;
import org.elasticsearch.xpack.core.ml.job.persistence.AnomalyDetectorsIndex;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.export.ChunkedZipSink;
import org.elasticsearch.xpack.ml.job.export.JobExportDatafeedJson;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;
import org.elasticsearch.xpack.ml.job.export.JobExportPreflight;
import org.elasticsearch.xpack.ml.job.export.JobExportProbe;
import org.elasticsearch.xpack.ml.job.export.JobExportSelection;
import org.elasticsearch.xpack.ml.job.export.JobExportStateAccess;
import org.elasticsearch.xpack.ml.job.export.JobExportStreamer;
import org.elasticsearch.xpack.ml.job.persistence.JobResultsProvider;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.xpack.core.ml.utils.ToXContentParams.EXCLUDE_GENERATED;

/** Runs every check that can fail before the first byte, then returns a response that streams the bundle. */
public class TransportExportJobAction extends HandledTransportAction<ExportJobAction.Request, ExportJobAction.Response> {

    /** Wait before each retry of a missing model state document of an open job. Set by the spike run, see research/seqno-check-java.md. */
    static final long[] MODEL_STATE_BACKOFF_MILLIS = parseBackoff(System.getProperty("padj.export.model_backoff_ms", "100,200,400"));

    private static final ToXContent.Params EXCLUDE_GENERATED_PARAMS = new ToXContent.MapParams(Map.of(EXCLUDE_GENERATED, "true"));

    private final ClusterService clusterService;
    private final JobManager jobManager;
    private final JobResultsProvider jobResultsProvider;
    private final DatafeedConfigProvider datafeedConfigProvider;
    private final JobExportStateAccess stateAccess;
    private final MlControllerHolder mlControllerHolder;
    private final ThreadPool threadPool;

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
        this.clusterService = clusterService;
        this.jobManager = jobManager;
        this.jobResultsProvider = jobResultsProvider;
        this.datafeedConfigProvider = datafeedConfigProvider;
        this.stateAccess = new JobExportStateAccess(client, this::stateWriteIndex);
        this.mlControllerHolder = mlControllerHolder;
        this.threadPool = transportService.getThreadPool();
    }

    @Override
    protected void doExecute(Task task, ExportJobAction.Request request, ActionListener<ExportJobAction.Response> listener) {
        JobExportProbe probe = new JobExportProbe(request.getJobId(), task.getHeader(Task.X_OPAQUE_ID_HTTP_HEADER));
        jobManager.getJob(request.getJobId(), listener.delegateFailureAndWrap((l, job) -> {
            String snapshotId = JobExportSelection.snapshotIdToExport(job, request.getSnapshotId());
            jobResultsProvider.getModelSnapshot(job.getId(), snapshotId, true, result -> {
                if (result == null) {
                    l.onFailure(
                        new ResourceNotFoundException(Messages.getMessage(Messages.REST_NO_SUCH_MODEL_SNAPSHOT, snapshotId, job.getId()))
                    );
                    return;
                }
                ModelSnapshot snapshot = result.result;
                findDatafeed(job, l.delegateFailureAndWrap((l2, datafeed) -> {
                    boolean jobOpen = isOpen(job);
                    JobExportPreflight.run(
                        job,
                        snapshot,
                        jobOpen,
                        stateAccess,
                        stateAccess,
                        new JobExportPreflight.Retry(MODEL_STATE_BACKOFF_MILLIS, this::schedule),
                        0,
                        probe,
                        ActionListener.wrap(stateDocs -> {
                            probe.preflightDone("ok");
                            l2.onResponse(buildResponse(job, snapshot, datafeed, stateDocs, probe));
                        }, e -> {
                            probe.preflightDone(e.getMessage().substring(0, Math.min(40, e.getMessage().length())));
                            l2.onFailure(e);
                        })
                    );
                }));
            }, l::onFailure);
        }));
    }

    private String stateWriteIndex() {
        var alias = clusterService.state().metadata().getDefaultProject().getIndicesLookup().get(AnomalyDetectorsIndex.jobStateIndexWriteAlias());
        return alias == null || alias.getWriteIndex() == null ? null : alias.getWriteIndex().getName();
    }

    private boolean isOpen(Job job) {
        var tasks = PersistentTasksCustomMetadata.get(clusterService.state().metadata().getDefaultProject());
        return MlTasks.getJobState(job.getId(), tasks).isAnyOf(JobState.OPENED, JobState.OPENING);
    }

    private void schedule(long delayMillis, Runnable task) {
        threadPool.schedule(task, TimeValue.timeValueMillis(delayMillis), threadPool.generic());
    }

    private void findDatafeed(Job job, ActionListener<DatafeedConfig> listener) {
        datafeedConfigProvider.findDatafeedIdsForJobIds(List.of(job.getId()), listener.delegateFailureAndWrap((l, ids) -> {
            if (ids.isEmpty()) {
                l.onResponse(null);
            } else {
                datafeedConfigProvider.getDatafeedConfig(
                    ids.iterator().next(),
                    null,
                    l.delegateFailureAndWrap((l2, b) -> { l2.onResponse(b.build()); })
                );
            }
        }));
    }

    private ExportJobAction.Response buildResponse(
        Job job,
        ModelSnapshot snapshot,
        @Nullable DatafeedConfig datafeed,
        JobExportPreflight.StateDocs stateDocs,
        JobExportProbe probe
    ) throws IOException {
        var state = clusterService.state();
        var jobState = MlTasks.getJobState(job.getId(), PersistentTasksCustomMetadata.get(state.metadata().getDefaultProject()));
        var source = JobExportManifest.Source.local(state.metadata().clusterUUID(), mlControllerHolder);
        var plan = new JobExportStreamer.Plan(
            job.getId(),
            snapshot.getSnapshotId(),
            job.getAnalysisConfig().getCategorizationFieldName() != null,
            JobExportManifest.build(
                Instant.now(),
                source,
                job,
                jobState,
                snapshot,
                datafeed,
                stateDocs.modelStateDocIds(),
                stateDocs.categorizerStateDocIds()
            ),
            toJson(job),
            datafeed == null ? null : JobExportDatafeedJson.toJson(datafeed),
            toJson(snapshot),
            stateDocs.modelStateDocIds(),
            stateDocs.categorizerStateDocIds(),
            stateDocs.categorizerPositions()
        );
        return new ExportJobAction.Response(
            job.getId() + "-export",
            zip -> new JobExportStreamer(
                plan,
                new ChunkedZipSink(zip),
                stateAccess,
                l -> jobManager.getJob(job.getId(), l.delegateFailureAndWrap((l2, current) -> l2.onResponse(current.getModelSnapshotId()))),
                probe
            ).start()
        );
    }

    /** Comma separated waits. {@code 20x750} stands for 750 waits of 20 ms. */
    private static long[] parseBackoff(String spec) {
        return java.util.Arrays.stream(spec.split(","))
            .flatMapToLong(t -> t.contains("x") ? java.util.Collections.nCopies(Integer.parseInt(t.split("x")[1]), Long.parseLong(t.split("x")[0])).stream().mapToLong(Long::longValue) : java.util.stream.LongStream.of(Long.parseLong(t)))
            .toArray();
    }

    private static BytesReference toJson(ToXContent value) throws IOException {
        return XContentHelper.toXContent(value, XContentType.JSON, EXCLUDE_GENERATED_PARAMS, false);
    }
}
