/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.common.Strings;
import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.BlobStore;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.regex.Regex;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse;
import org.elasticsearch.xpack.core.ml.action.BulkJobsResponse.JobResult;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.core.ml.action.ImportJobsAction;
import org.elasticsearch.xpack.core.ml.utils.MlStrings;
import org.elasticsearch.xpack.ml.datafeed.persistence.DatafeedConfigProvider;
import org.elasticsearch.xpack.ml.job.persistence.JobConfigProvider;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Imports the job directories of an export one after the other. The jobs are independent: a job that fails or is cancelled is cleaned
 * up and the next one starts. The collision check covers the whole selection before the first write. The calls block.
 */
public final class BulkImporter {

    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    private record Candidate(String directory, ImportManifest manifest, String targetJobId, @Nullable String targetFeedId) {}

    private final JobConfigProvider jobConfigProvider;
    private final DatafeedConfigProvider datafeedConfigProvider;
    private final JobImporter importer;
    private final ImportDryRun dryRun;

    public BulkImporter(
        JobConfigProvider jobConfigProvider,
        DatafeedConfigProvider datafeedConfigProvider,
        JobImporter importer,
        ImportDryRun dryRun
    ) {
        this.jobConfigProvider = jobConfigProvider;
        this.datafeedConfigProvider = datafeedConfigProvider;
        this.importer = importer;
        this.dryRun = dryRun;
    }

    public BulkJobsResponse run(CancellableTask task, ImportJobsAction.Request request, BlobStore store, BlobPath root) throws IOException {
        Map<String, BlobContainer> directories = new TreeMap<>(store.blobContainer(root.add("jobs")).children(PURPOSE));
        List<JobResult> results = new ArrayList<>();
        List<Candidate> selected = new ArrayList<>();
        for (String pattern : request.jobIds()) {
            if (Regex.isSimpleMatchPattern(pattern) == false && directories.containsKey(pattern) == false) {
                results.add(new JobResult(pattern, null, BulkJobsResponse.FAILED, "job_in_export", "the export has no job [" + pattern + "].", Map.of()));
            }
        }
        for (String directory : directories.keySet()) {
            if (request.jobIds().isEmpty() || Regex.simpleMatch(request.jobIds(), directory)) {
                readManifest(store, root, request, directory, selected, results);
            }
        }

        List<JobResult> collisions = collisions(selected, request);
        if (collisions.isEmpty() == false) {
            if (request.dryRun() == false) {
                throw new ImportFailure("id_collision", RestStatus.CONFLICT, collisions.size() + " of " + selected.size() + " jobs collide. " + describe(collisions));
            }
            results.addAll(collisions);
            Set<String> collided = new HashSet<>();
            collisions.forEach(c -> collided.add(c.jobId()));
            selected.removeIf(c -> collided.contains(c.directory()));
        }

        for (Candidate candidate : selected) {
            if (task.isCancelled()) {
                results.add(new JobResult(candidate.directory(), candidate.targetJobId(), BulkJobsResponse.NOT_STARTED, null, null, Map.of()));
            } else {
                results.add(importOne(task, request, store, root, candidate));
            }
        }
        ImportTiming.logAndReset();
        return new BulkJobsResponse(request.name(), request.dryRun(), results, request.dryRun() ? ImportDryRun.CHECKS_NOT_RUN : List.of());
    }

    /** A job directory without checksums.json or with a manifest that does not parse fails alone. */
    private void readManifest(BlobStore store, BlobPath root, ImportJobsAction.Request request, String directory, List<Candidate> selected, List<JobResult> results) {
        try (EntrySource source = new BlobBundleSource(store, root, PURPOSE, directory)) {
            ImportManifest manifest = ImportManifest.parse(source.next().content());
            String targetJobId = request.targetJobId(manifest.job().jobId());
            String sourceFeed = manifest.job().datafeedId();
            String targetFeed = sourceFeed == null ? null : ImportRewrite.targetDatafeedId(sourceFeed, manifest.job().jobId(), targetJobId);
            selected.add(new Candidate(directory, manifest, targetJobId, targetFeed));
        } catch (Exception e) {
            results.add(failed(directory, null, e));
        }
    }

    /** Every target ID that is invalid, used twice in the selection, or taken on the target. Two calls cover all jobs. */
    private List<JobResult> collisions(List<Candidate> selected, ImportJobsAction.Request request) {
        List<JobResult> found = new ArrayList<>();
        Map<String, String> seen = new HashMap<>();
        List<String> jobIds = new ArrayList<>();
        List<String> feedIds = new ArrayList<>();
        for (Candidate c : selected) {
            if (MlStrings.isValidId(c.targetJobId()) == false) {
                found.add(collision(c, "job_config_valid", "[" + c.targetJobId() + "] is not a valid job ID."));
            } else if (seen.putIfAbsent(c.targetJobId(), c.directory()) != null) {
                found.add(collision(c, "duplicate_target", "[" + c.targetJobId() + "] is the target of [" + seen.get(c.targetJobId()) + "] too."));
            } else {
                jobIds.add(c.targetJobId());
                if (c.targetFeedId() != null) {
                    feedIds.add(c.targetFeedId());
                }
            }
        }
        Set<String> existingJobs = existing(jobIds, true);
        Set<String> existingFeeds = existing(feedIds, false);
        for (Candidate c : selected) {
            if (existingJobs.contains(c.targetJobId())) {
                found.add(collision(c, "job_exists", "a job with the ID [" + c.targetJobId() + "] exists."));
            } else if (c.targetFeedId() != null && existingFeeds.contains(c.targetFeedId())) {
                found.add(collision(c, "datafeed_exists", "a datafeed with the ID [" + c.targetFeedId() + "] exists."));
            }
        }
        return found;
    }

    private Set<String> existing(List<String> ids, boolean jobs) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        PlainActionFuture<List<String>> matched = new PlainActionFuture<>();
        if (jobs) {
            jobConfigProvider.jobIdMatches(ids, matched);
        } else {
            datafeedConfigProvider.datafeedIdMatches(ids, matched);
        }
        return new HashSet<>(matched.actionGet());
    }

    private JobResult importOne(CancellableTask task, ImportJobsAction.Request request, BlobStore store, BlobPath root, Candidate c) {
        try {
            // The verify pass of Q22 runs before the first write, so a damaged job directory needs no cleanup.
            Map<String, byte[]> config = ImportDryRun.verify(new BlobBundleSource(store, root, PURPOSE, c.directory()));
            if (request.dryRun()) {
                var warnings = dryRun.run(c.manifest(), c.targetJobId(), c.targetFeedId(), config);
                return new JobResult(c.directory(), c.targetJobId(), BulkJobsResponse.VALID, null, null, details(c, warnings));
            }
            EntrySource source = new CancellableSource(new BlobBundleSource(store, root, PURPOSE, c.directory()), task);
            ImportJobAction.Response done = importer.run(source, c.targetJobId());
            return new JobResult(c.directory(), c.targetJobId(), BulkJobsResponse.COMPLETED, null, null, details(c, done.getWarnings()));
        } catch (TaskCancelledException e) {
            return new JobResult(c.directory(), c.targetJobId(), BulkJobsResponse.CANCELLED, null, null, Map.of());
        } catch (Exception e) {
            return failed(c.directory(), c.targetJobId(), e);
        }
    }

    private static Map<String, Object> details(Candidate c, List<ImportJobAction.Warning> warnings) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("snapshot_id", c.manifest().job().snapshotId());
        if (c.targetFeedId() != null) {
            details.put("datafeed_id", c.targetFeedId());
        }
        if (warnings.isEmpty() == false) {
            details.put("warnings", warnings.stream().map(w -> Map.of("check", w.check(), "message", w.message())).toList());
        }
        return details;
    }

    private static JobResult collision(Candidate c, String check, String message) {
        return new JobResult(c.directory(), c.targetJobId(), BulkJobsResponse.FAILED, check, message, Map.of());
    }

    private static JobResult failed(String directory, @Nullable String targetJobId, Exception e) {
        String check = e instanceof ElasticsearchException ee && ee.getMetadata(ImportFailure.CHECK_METADATA) != null
            ? ee.getMetadata(ImportFailure.CHECK_METADATA).get(0)
            : "import_failed";
        return new JobResult(directory, targetJobId, BulkJobsResponse.FAILED, check, Strings.cleanTruncate(e.getMessage(), 300), Map.of());
    }

    private static String describe(List<JobResult> collisions) {
        return collisions.stream().limit(5).map(c -> c.check() + " [" + c.targetJobId() + "]").toList().toString();
    }

    /** Checks the cancel flag before each blob. A cancel after the first write ends in the importer's own cleanup of the job. */
    private record CancellableSource(EntrySource delegate, CancellableTask task) implements EntrySource {
        @Override
        public BundleReader.Entry next() {
            if (task.isCancelled()) {
                throw new TaskCancelledException("the import was cancelled");
            }
            return delegate.next();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
