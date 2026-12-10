/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.ResourceNotFoundException;
import org.elasticsearch.action.DocWriteResponse;
import org.elasticsearch.action.admin.indices.refresh.RefreshRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.support.IndicesOptions;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.action.support.broadcast.BroadcastResponse;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.cluster.metadata.IndexNameExpressionResolver;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.unit.ByteSizeValue;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.transport.RemoteClusterService;
import org.elasticsearch.xcontent.NamedXContentRegistry;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xcontent.XContentParserConfiguration;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xcontent.json.JsonXContent;
import org.elasticsearch.xpack.core.ml.action.DeleteDatafeedAction;
import org.elasticsearch.xpack.core.ml.action.DeleteJobAction;
import org.elasticsearch.xpack.core.ml.action.GetDatafeedsAction;
import org.elasticsearch.xpack.core.ml.action.GetFiltersAction;
import org.elasticsearch.xpack.core.ml.action.GetJobsAction;
import org.elasticsearch.xpack.core.ml.action.PutDatafeedAction;
import org.elasticsearch.xpack.core.ml.action.PutJobAction;
import org.elasticsearch.xpack.core.ml.action.RevertModelSnapshotAction;
import org.elasticsearch.xpack.core.ml.action.UpdateJobAction;
import org.elasticsearch.xpack.core.ml.job.config.Blocked;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.config.JobUpdate;
import org.elasticsearch.xpack.core.ml.job.persistence.AnomalyDetectorsIndex;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/**
 * The target of an import on this cluster. Calls block, so they must not run on a transport thread. Job, datafeed, revert and delete
 * calls run as the caller. Writes of snapshot and state documents run under the ML origin, as the native process persistence does.
 */
public final class ClientImportTarget implements JobImporter.Target {

    private final Client client;
    private final TaskId lease;
    private final ClusterService clusterService;
    private final MlControllerHolder mlControllerHolder;
    private final IndexNameExpressionResolver indexNameExpressionResolver;
    private final NamedXContentRegistry xContentRegistry;
    private final RemoteClusterService remoteClusterService;

    public ClientImportTarget(
        Client client,
        @Nullable TaskId lease,
        ClusterService clusterService,
        MlControllerHolder mlControllerHolder,
        IndexNameExpressionResolver indexNameExpressionResolver,
        NamedXContentRegistry xContentRegistry,
        RemoteClusterService remoteClusterService
    ) {
        this.client = client;
        this.lease = lease;
        this.clusterService = clusterService;
        this.mlControllerHolder = mlControllerHolder;
        this.indexNameExpressionResolver = indexNameExpressionResolver;
        this.xContentRegistry = xContentRegistry;
        this.remoteClusterService = remoteClusterService;
    }

    @Override
    public JobExportManifest.Source localSource() {
        return JobExportManifest.Source.local(clusterService.state().metadata().clusterUUID(), mlControllerHolder);
    }

    // An explicit ID that does not exist fails with 404 whatever allow_no_match says, so "not found" means "does not exist".
    @Override
    public boolean jobExists(String jobId) {
        try {
            return client.execute(GetJobsAction.INSTANCE, new GetJobsAction.Request(jobId)).actionGet().getResponse().count() > 0;
        } catch (ResourceNotFoundException e) {
            return false;
        }
    }

    @Override
    public boolean datafeedExists(String datafeedId) {
        try {
            return client.execute(GetDatafeedsAction.INSTANCE, new GetDatafeedsAction.Request(datafeedId))
                .actionGet()
                .getResponse()
                .count() > 0;
        } catch (ResourceNotFoundException e) {
            return false;
        }
    }

    @Override
    public List<String> missingFilters(List<String> filterIds) {
        List<String> missing = new ArrayList<>();
        for (String id : filterIds) {
            try {
                if (client.execute(GetFiltersAction.INSTANCE, new GetFiltersAction.Request(id)).actionGet().getFilters().count() == 0) {
                    missing.add(id);
                }
            } catch (ResourceNotFoundException e) {
                missing.add(id);
            }
        }
        return missing;
    }

    @Override
    public boolean isRemoteClusterRegistered(String alias) {
        return remoteClusterService.getRegisteredRemoteClusterNames().contains(alias);
    }

    @Override
    public JobImporter.CreatedJob putJob(String jobId, BytesReference config, @Nullable TaskId lease) {
        try (XContentParser parser = parser(config)) {
            var request = PutJobAction.Request.parseRequest(jobId, parser, SearchRequest.DEFAULT_INDICES_OPTIONS);
            if (lease != null) {
                // The REST parser rejects the internal field. The import is the only caller that sets it, in the same write as the job.
                request.getJobBuilder().setBlocked(new Blocked(Blocked.Reason.IMPORT, lease));
            }
            Job job = client.execute(PutJobAction.INSTANCE, request).actionGet().getResponse();
            Long limitMb = job.getAnalysisLimits() == null ? null : job.getAnalysisLimits().getModelMemoryLimit();
            return new JobImporter.CreatedJob(limitMb == null ? null : ByteSizeValue.ofMb(limitMb).getBytes());
        } catch (IOException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "job.json cannot be read.", e);
        } catch (IllegalArgumentException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "job.json is not valid. " + e.getMessage(), e);
        } catch (ElasticsearchException e) {
            e.addMetadata(ImportFailure.CHECK_METADATA, "job_config_valid");
            throw e;
        }
    }

    @Override
    public void putDatafeed(String datafeedId, BytesReference config) {
        try (XContentParser parser = parser(config)) {
            var request = PutDatafeedAction.Request.parseRequest(datafeedId, SearchRequest.DEFAULT_INDICES_OPTIONS, parser);
            client.execute(PutDatafeedAction.INSTANCE, request).actionGet();
        } catch (IOException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "datafeed.json cannot be read.", e);
        } catch (IllegalArgumentException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "datafeed.json is not valid. " + e.getMessage(), e);
        } catch (ElasticsearchException e) {
            e.addMetadata(ImportFailure.CHECK_METADATA, "job_config_valid");
            throw e;
        }
    }

    @Override
    public void ensureStateIndexAndAlias() {
        PlainActionFuture<Boolean> done = new PlainActionFuture<>();
        AnomalyDetectorsIndex.createStateIndexAndAliasIfNecessaryAndWaitForYellow(
            client,
            clusterService.state().metadata().getProject(),
            indexNameExpressionResolver,
            TimeValue.timeValueSeconds(30),
            done
        );
        done.actionGet();
    }

    @Override
    public void writeSnapshot(String jobId, String docId, BytesReference source) {
        index(AnomalyDetectorsIndex.resultsWriteAlias(jobId), docId, source, true);
    }

    @Override
    public void writeState(String docId, BytesReference source, boolean refresh) {
        index(AnomalyDetectorsIndex.jobStateIndexWriteAlias(), docId, source, refresh);
    }

    private void index(String alias, String docId, BytesReference source, boolean refresh) {
        IndexRequest request = new IndexRequest(alias).id(docId).source(source, XContentType.JSON);
        request.setRefreshPolicy(refresh ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.NONE);
        PlainActionFuture<DocWriteResponse> done = new PlainActionFuture<>();
        executeAsyncWithOrigin(client.threadPool().getThreadContext(), ML_ORIGIN, request, done, client::index);
        done.actionGet();
    }

    @Override
    public String revert(String jobId, String snapshotId) {
        var request = new RevertModelSnapshotAction.Request(jobId, snapshotId);
        request.setDeleteInterveningResults(true);
        request.setImportLease(lease);
        return client.execute(RevertModelSnapshotAction.INSTANCE, request).actionGet().getModel().getSnapshotId();
    }

    @Override
    public JobImporter.CurrentJob currentJob(String jobId) {
        Job job = client.execute(GetJobsAction.INSTANCE, new GetJobsAction.Request(jobId)).actionGet().getResponse().results().get(0);
        return new JobImporter.CurrentJob(job.getModelSnapshotId(), job.getGroups());
    }

    @Override
    public void removeLease(String jobId) {
        var update = new JobUpdate.Builder(jobId).setBlocked(Blocked.none()).build();
        PlainActionFuture<PutJobAction.Response> done = new PlainActionFuture<>();
        executeAsyncWithOrigin(client, ML_ORIGIN, UpdateJobAction.INSTANCE, UpdateJobAction.Request.internal(jobId, update), done);
        done.actionGet();
    }

    @Override
    public void deleteDatafeed(String datafeedId) {
        var request = new DeleteDatafeedAction.Request(datafeedId);
        request.setForce(true);
        client.execute(DeleteDatafeedAction.INSTANCE, request).actionGet();
    }

    @Override
    public void deleteJob(String jobId) {
        // Delete job removes state documents with a delete-by-query, which skips documents that are not yet visible to search.
        var refresh = new RefreshRequest(AnomalyDetectorsIndex.jobStateIndexPatterns());
        refresh.indicesOptions(IndicesOptions.lenientExpandOpenHidden());
        PlainActionFuture<BroadcastResponse> refreshed = new PlainActionFuture<>();
        executeAsyncWithOrigin(client.threadPool().getThreadContext(), ML_ORIGIN, refresh, refreshed, client.admin().indices()::refresh);
        refreshed.actionGet();
        var request = new DeleteJobAction.Request(jobId);
        request.setForce(true);
        client.execute(DeleteJobAction.INSTANCE, request).actionGet();
    }

    private XContentParser parser(BytesReference json) throws IOException {
        return JsonXContent.jsonXContent.createParser(XContentParserConfiguration.EMPTY.withRegistry(xContentRegistry), json.streamInput());
    }
}
