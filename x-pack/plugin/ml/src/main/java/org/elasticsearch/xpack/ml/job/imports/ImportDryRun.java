/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.index.analysis.AnalysisRegistry;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.NamedXContentRegistry;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xcontent.XContentParserConfiguration;
import org.elasticsearch.xcontent.json.JsonXContent;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.core.ml.action.PutDatafeedAction;
import org.elasticsearch.xpack.core.ml.action.PutJobAction;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedJobValidator;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.ml.job.JobManager;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every check of one job that needs no write. The job and the datafeed are validated against the in-memory config with the checks of
 * put job and put datafeed that write nothing. The calls block.
 */
public final class ImportDryRun {

    /** The checks a dry run cannot run. The datafeed half of the config check runs, so it is not listed. */
    static final List<String> CHECKS_NOT_RUN = List.of("revert_done", "indexing_pressure", "cleanup", "datafeed_index_privileges");

    private final JobImporter.Target target;
    private final JobManager jobManager;
    private final AnalysisRegistry analysisRegistry;
    private final ClusterService clusterService;
    private final NamedXContentRegistry xContentRegistry;

    public ImportDryRun(
        JobImporter.Target target,
        JobManager jobManager,
        AnalysisRegistry analysisRegistry,
        ClusterService clusterService,
        NamedXContentRegistry xContentRegistry
    ) {
        this.target = target;
        this.jobManager = jobManager;
        this.analysisRegistry = analysisRegistry;
        this.clusterService = clusterService;
        this.xContentRegistry = xContentRegistry;
    }

    /** Reads every blob and compares it with checksums.json (the verify pass). Returns job.json and datafeed.json by entry name. */
    static Map<String, byte[]> verify(EntrySource source) throws IOException {
        Map<String, String> read = new LinkedHashMap<>();
        Map<String, byte[]> config = new LinkedHashMap<>();
        byte[] trailer = null;
        try (source) {
            for (BundleReader.Entry entry = source.next(); entry != null; entry = source.next()) {
                if (JobExportManifest.CHECKSUMS_ENTRY.equals(entry.name())) {
                    trailer = entry.content();
                } else {
                    read.put(entry.name(), entry.sha256());
                    if (entry.name().endsWith("/job.json") || entry.name().endsWith("/datafeed.json")) {
                        config.put(entry.name(), entry.content());
                    }
                }
            }
        }
        if (trailer == null) {
            throw new ImportFailure("bundle_complete", RestStatus.BAD_REQUEST, "the job directory has no checksums.json.");
        }
        ImportChecks.checksums(trailer, read);
        return config;
    }

    List<Warning> run(ImportManifest manifest, String targetJobId, String targetFeedId, Map<String, byte[]> config) throws IOException {
        var local = target.localSource();
        ImportChecks.sameBuild(manifest.source(), local);
        ImportChecks.entryCounts(manifest.job());
        List<String> missingFilters = target.missingFilters(manifest.job().filterIds());
        if (missingFilters.isEmpty() == false) {
            throw new ImportFailure("filters_exist", RestStatus.BAD_REQUEST, "the filter lists " + missingFilters + " do not exist.");
        }
        List<Warning> warnings = new ArrayList<>(ImportChecks.platformWarnings(manifest.source(), local));
        String sourceJobId = manifest.job().jobId();
        Map<String, Object> jobConfig = ImportRewrite.toMap(config.get("jobs/" + sourceJobId + "/job.json"), "job.json");
        boolean categorizes = jobConfig.get("analysis_config") instanceof Map<?, ?> ac && ac.get("categorization_field_name") != null;
        ImportChecks.categorizerStateRequired(categorizes, manifest.job());
        warnings.addAll(ImportChecks.freeTextWarnings(jobConfig, sourceJobId, targetJobId));
        Map<String, Object> inProgress = ImportRewrite.customSettingsWithMarker(jobConfig.get("custom_settings"), "in_progress", manifest);
        Job job = validateJob(targetJobId, BytesReference.toBytes(ImportRewrite.toJson(ImportRewrite.jobConfig(jobConfig, targetJobId, inProgress))));
        if (targetFeedId != null) {
            Map<String, Object> feed = ImportRewrite.toMap(config.get("jobs/" + sourceJobId + "/datafeed.json"), "datafeed.json");
            validateDatafeed(targetFeedId, ImportRewrite.toJson(ImportRewrite.datafeedConfig(feed, targetFeedId, targetJobId)), job);
        }
        return warnings;
    }

    private Job validateJob(String jobId, byte[] config) throws IOException {
        try (XContentParser parser = parser(config)) {
            var request = PutJobAction.Request.parseRequest(jobId, parser, SearchRequest.DEFAULT_INDICES_OPTIONS);
            return jobManager.validatedJob(request.getJobBuilder(), analysisRegistry, clusterService.state());
        } catch (IllegalArgumentException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "job.json is not valid. " + e.getMessage(), e);
        }
    }

    private void validateDatafeed(String feedId, BytesReference config, Job job) throws IOException {
        try (XContentParser parser = parser(BytesReference.toBytes(config))) {
            DatafeedConfig datafeed = PutDatafeedAction.Request.parseRequest(feedId, SearchRequest.DEFAULT_INDICES_OPTIONS, parser)
                .getDatafeed();
            DatafeedConfig.validateAggregations(datafeed.getParsedAggregations(xContentRegistry));
            DatafeedJobValidator.validate(datafeed, job, xContentRegistry);
        } catch (IllegalArgumentException | ElasticsearchException e) {
            throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "datafeed.json is not valid. " + e.getMessage(), e);
        }
    }

    private XContentParser parser(byte[] json) throws IOException {
        return JsonXContent.jsonXContent.createParser(XContentParserConfiguration.EMPTY.withRegistry(xContentRegistry), json);
    }
}
