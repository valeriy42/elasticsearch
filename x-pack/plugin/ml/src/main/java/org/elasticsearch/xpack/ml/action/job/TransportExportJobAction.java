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
import org.elasticsearch.cluster.metadata.Metadata;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.persistent.PersistentTasksCustomMetadata;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.action.util.PageParams;
import org.elasticsearch.xpack.core.ml.MlTasks;
import org.elasticsearch.xpack.core.ml.action.ExportJobAction;
import org.elasticsearch.xpack.core.ml.action.GetCalendarsAction;
import org.elasticsearch.xpack.core.ml.action.GetFiltersAction;
import org.elasticsearch.xpack.core.ml.calendars.Calendar;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.messages.Messages;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.export.ChunkedZipSink;
import org.elasticsearch.xpack.ml.job.export.JobExportCategories;
import org.elasticsearch.xpack.ml.job.export.JobExportDatafeedJson;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;
import org.elasticsearch.xpack.ml.job.export.JobExportPreflight;
import org.elasticsearch.xpack.ml.job.export.JobExportSelection;
import org.elasticsearch.xpack.ml.job.export.JobExportStateAccess;
import org.elasticsearch.xpack.ml.job.export.JobExportStreamer;
import org.elasticsearch.xpack.ml.job.persistence.JobResultsProvider;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.elasticsearch.xpack.core.ml.utils.ToXContentParams.EXCLUDE_GENERATED;

/** Runs every check that can fail before the first byte, then returns a response that streams the bundle. */
public class TransportExportJobAction extends HandledTransportAction<ExportJobAction.Request, ExportJobAction.Response> {

    private static final ToXContent.Params EXCLUDE_GENERATED_PARAMS = new ToXContent.MapParams(Map.of(EXCLUDE_GENERATED, "true"));

    private static final int MAX_CALENDARS = 10_000;
    private static final JobExportPreflight.StateDocs EMPTY_STATE = new JobExportPreflight.StateDocs(List.of(), List.of());

    private final Client client;
    private final ClusterService clusterService;
    private final JobManager jobManager;
    private final JobResultsProvider jobResultsProvider;
    private final DatafeedConfigProvider datafeedConfigProvider;
    private final JobExportStateAccess stateAccess;
    private final MlControllerHolder mlControllerHolder;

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
        this.client = client;
        this.clusterService = clusterService;
        this.jobManager = jobManager;
        this.jobResultsProvider = jobResultsProvider;
        this.datafeedConfigProvider = datafeedConfigProvider;
        this.stateAccess = new JobExportStateAccess(client);
        this.mlControllerHolder = mlControllerHolder;
    }

    @Override
    protected void doExecute(Task task, ExportJobAction.Request request, ActionListener<ExportJobAction.Response> listener) {
        jobManager.getJob(request.getJobId(), listener.delegateFailureAndWrap((l, job) -> {
            String snapshotId = JobExportSelection.snapshotIdToExport(job, request.getSnapshotId());
            findDatafeed(job, l.delegateFailureAndWrap((l2, datafeed) -> {
                readFilters(
                    new TreeSet<>(job.getAnalysisConfig().extractReferencedFilters()).iterator(),
                    new TreeMap<>(),
                    l2.delegateFailureAndWrap((l3, filters) -> {
                        findCalendars(job, l3.delegateFailureAndWrap((l4, calendars) -> {
                            if (snapshotId == null) {
                                l4.onResponse(buildResponse(job, null, datafeed, filters, calendars, EMPTY_STATE, 0, noCategories()));
                            } else {
                                exportWithSnapshot(job, snapshotId, datafeed, filters, calendars, l4);
                            }
                        }));
                    })
                );
            }));
        }));
    }

    private void exportWithSnapshot(
        Job job,
        String snapshotId,
        @Nullable DatafeedConfig datafeed,
        Map<String, BytesReference> filters,
        List<String> calendars,
        ActionListener<ExportJobAction.Response> listener
    ) {
        jobResultsProvider.getModelSnapshot(job.getId(), snapshotId, true, result -> {
            if (result == null) {
                listener.onFailure(
                    new ResourceNotFoundException(Messages.getMessage(Messages.REST_NO_SUCH_MODEL_SNAPSHOT, snapshotId, job.getId()))
                );
                return;
            }
            ModelSnapshot snapshot = result.result;
            JobExportPreflight.run(job, snapshot, stateAccess, listener.delegateFailureAndWrap((l, stateDocs) -> {
                if (job.getAnalysisConfig().getCategorizationFieldName() == null) {
                    l.onResponse(buildResponse(job, snapshot, datafeed, filters, calendars, stateDocs, 0, noCategories()));
                    return;
                }
                var categories = new JobExportCategories(client, job.getId(), snapshot.getModelSizeStats().getTotalCategoryCount());
                categories.count(l.delegateFailureAndWrap((l2, count) -> {
                    l2.onResponse(buildResponse(job, snapshot, datafeed, filters, calendars, stateDocs, count, categories));
                }));
            }));
        }, listener::onFailure);
    }

    private void readFilters(Iterator<String> ids, Map<String, BytesReference> out, ActionListener<Map<String, BytesReference>> listener) {
        if (ids.hasNext() == false) {
            listener.onResponse(out);
            return;
        }
        String id = ids.next();
        client.execute(GetFiltersAction.INSTANCE, new GetFiltersAction.Request(id), listener.delegateFailureAndWrap((l, response) -> {
            out.put(id, toJson(response.getFilters().results().get(0), ToXContent.EMPTY_PARAMS));
            readFilters(ids, out, l);
        }));
    }

    /** The IDs of the calendars that apply to the job by its ID, one of its groups or {@code _all}. */
    private void findCalendars(Job job, ActionListener<List<String>> listener) {
        var request = new GetCalendarsAction.Request();
        request.setPageParams(new PageParams(0, MAX_CALENDARS));
        client.execute(GetCalendarsAction.INSTANCE, request, listener.delegateFailureAndWrap((l, response) -> {
            Set<String> appliesTo = new HashSet<>(job.getGroups());
            appliesTo.add(job.getId());
            appliesTo.add(Metadata.ALL);
            l.onResponse(
                response.getCalendars()
                    .results()
                    .stream()
                    .filter(c -> c.getJobIds().stream().anyMatch(appliesTo::contains))
                    .map(Calendar::getId)
                    .sorted()
                    .toList()
            );
        }));
    }

    private static JobExportStreamer.CategoryReader noCategories() {
        return listener -> listener.onResponse(null);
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
        @Nullable ModelSnapshot snapshot,
        @Nullable DatafeedConfig datafeed,
        Map<String, BytesReference> filters,
        List<String> calendarIds,
        JobExportPreflight.StateDocs stateDocs,
        int categoryDefinitions,
        JobExportStreamer.CategoryReader categoryReader
    ) throws IOException {
        var state = clusterService.state();
        var jobState = MlTasks.getJobState(job.getId(), PersistentTasksCustomMetadata.get(state.metadata().getDefaultProject()));
        var source = JobExportManifest.Source.local(state.metadata().clusterUUID(), mlControllerHolder);
        int categoryChunks = JobExportCategories.chunks(categoryDefinitions);
        var plan = new JobExportStreamer.Plan(
            job.getId(),
            snapshot == null ? null : snapshot.getSnapshotId(),
            job.getAnalysisConfig().getCategorizationFieldName() != null,
            JobExportManifest.build(
                Instant.now(),
                source,
                job,
                jobState,
                snapshot,
                datafeed,
                stateDocs.modelStateDocIds(),
                stateDocs.categorizerStateDocIds(),
                categoryDefinitions,
                categoryChunks,
                calendarIds
            ),
            toJson(job),
            datafeed == null ? null : JobExportDatafeedJson.toJson(datafeed),
            filters,
            snapshot == null ? null : toJson(snapshot),
            stateDocs.modelStateDocIds(),
            stateDocs.categorizerStateDocIds(),
            categoryChunks
        );
        return new ExportJobAction.Response(
            job.getId() + "-export",
            zip -> new JobExportStreamer(
                plan,
                new ChunkedZipSink(zip),
                stateAccess,
                l -> jobManager.getJob(job.getId(), l.delegateFailureAndWrap((l2, current) -> l2.onResponse(current.getModelSnapshotId()))),
                categoryReader
            ).start()
        );
    }

    private static BytesReference toJson(ToXContent value) throws IOException {
        return toJson(value, EXCLUDE_GENERATED_PARAMS);
    }

    private static BytesReference toJson(ToXContent value, ToXContent.Params params) throws IOException {
        return XContentHelper.toXContent(value, XContentType.JSON, params, false);
    }
}
