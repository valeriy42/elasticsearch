/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;
import org.elasticsearch.xpack.core.ml.utils.MlStrings;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Imports one job from a bundle stream. Entries are read in bundle order and at most one is in memory. The calls block, so this runs
 * on a thread that may block. The order of the writes is the order in the Import contract.
 */
public final class JobImporter {

    private static final Logger logger = LogManager.getLogger(JobImporter.class);

    /** What the importer needs from the target cluster. All calls block. */
    public interface Target {
        JobExportManifest.Source localSource();

        boolean jobExists(String jobId);

        boolean datafeedExists(String datafeedId);

        /** The items of the filter, or null if it does not exist. */
        @Nullable
        Set<String> filterItems(String filterId);

        /** Creates the filter. Returns false if a filter with this ID exists, which can happen when a parallel import won. */
        boolean putFilter(String filterId, BytesReference config);

        boolean isRemoteClusterRegistered(String alias);

        /** Creates the job. A rejected config fails with the put job error. */
        CreatedJob putJob(String jobId, BytesReference config);

        void putDatafeed(String datafeedId, BytesReference config);

        void ensureStateIndexAndAlias();

        void writeSnapshot(String jobId, String docId, BytesReference source);

        /** Indexes category definitions with the ID {@code <job>_category_definition_<category_id>}. The write is refreshed. */
        void writeCategoryDefinitions(String jobId, List<Map<String, Object>> definitions);

        /** Writes one state document. {@code refresh} makes this and all earlier writes visible. */
        void writeState(String docId, BytesReference source, boolean refresh);

        /** Reverts with delete_intervening_results=true and returns the snapshot ID of the response. */
        String revert(String jobId, String snapshotId);

        CurrentJob currentJob(String jobId);

        /** Replaces the custom settings of the job. */
        void setCustomSettings(String jobId, BytesReference customSettingsUpdate);

        void deleteDatafeed(String datafeedId);

        void deleteJob(String jobId);
    }

    public record CreatedJob(@Nullable Long modelMemoryLimitBytes) {}

    public record CurrentJob(@Nullable String modelSnapshotId, List<String> groups) {}

    private static final String CHECKSUMS = JobExportManifest.CHECKSUMS_ENTRY;

    private final Target target;

    public JobImporter(Target target) {
        this.target = target;
    }

    public ImportJobAction.Response run(InputStream bundle, @Nullable String targetJobIdParam) throws IOException {
        return run(new BundleReader(bundle), targetJobIdParam);
    }

    public ImportJobAction.Response run(EntrySource source, @Nullable String targetJobIdParam) throws IOException {
        try (EntrySource reader = source) {
            return new Run(reader, targetJobIdParam).execute();
        }
    }

    private final class Run {
        private final EntrySource reader;
        private final String targetJobIdParam;
        private final Map<String, String> checksums = new LinkedHashMap<>();
        private List<String> expected;
        private int next;
        private String createdJobId;
        private String createdDatafeedId;

        Run(EntrySource reader, @Nullable String targetJobIdParam) {
            this.reader = reader;
            this.targetJobIdParam = targetJobIdParam;
        }

        ImportJobAction.Response execute() throws IOException {
            BundleReader.Entry manifestEntry = reader.next();
            if (manifestEntry == null || manifestEntry.name().equals(JobExportManifest.MANIFEST_ENTRY) == false) {
                throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "the first entry of the bundle must be manifest.json.");
            }
            checksums.put(manifestEntry.name(), manifestEntry.sha256());
            ImportManifest manifest = ImportManifest.parse(manifestEntry.content());
            JobExportManifest.Source local = target.localSource();
            ImportChecks.sameBuild(manifest.source(), local);
            ImportChecks.entryCounts(manifest.job());

            String sourceJobId = manifest.job().jobId();
            String targetJobId = targetJobIdParam == null ? sourceJobId : targetJobIdParam;
            if (MlStrings.isValidId(targetJobId) == false) {
                throw new ImportFailure("job_config_valid", RestStatus.BAD_REQUEST, "[" + targetJobId + "] is not a valid job ID.");
            }
            String sourceFeedId = manifest.job().datafeedId();
            String targetFeedId = sourceFeedId == null ? null : ImportRewrite.targetDatafeedId(sourceFeedId, sourceJobId, targetJobId);
            if (target.jobExists(targetJobId)) {
                throw new ImportFailure("job_exists", RestStatus.CONFLICT, "a job with the ID [" + targetJobId + "] exists.");
            }
            if (targetFeedId != null && target.datafeedExists(targetFeedId)) {
                throw new ImportFailure("datafeed_exists", RestStatus.CONFLICT, "a datafeed with the ID [" + targetFeedId + "] exists.");
            }

            expected = new ArrayList<>(manifest.entryNames());
            expected.add(CHECKSUMS);
            List<Warning> warnings = new ArrayList<>(ImportChecks.platformWarnings(manifest.source(), local));
            warnings.addAll(ImportChecks.remoteAliasWarnings(manifest.job().remoteClusters(), target::isRemoteClusterRegistered));
            if (manifest.job().snapshotId() == null) {
                warnings.add(ImportChecks.noLearnedState());
            }
            if (manifest.job().calendarIds().isEmpty() == false) {
                warnings.add(ImportChecks.calendarsNotMoved(manifest.job().calendarIds()));
            }

            BundleReader.Entry jobEntry = expect();
            Map<String, Object> jobConfig = ImportRewrite.toMap(jobEntry.content(), jobEntry.name());
            boolean categorizes = jobConfig.get("analysis_config") instanceof Map<?, ?> ac && ac.get("categorization_field_name") != null;
            ImportChecks.categorizerStateRequired(categorizes, manifest.job());
            warnings.addAll(ImportChecks.freeTextWarnings(jobConfig, sourceJobId, targetJobId));
            Map<String, Object> inProgress = ImportRewrite.customSettingsWithMarker(
                jobConfig.get("custom_settings"),
                "in_progress",
                manifest
            );

            // Check 6. A rejected config passes its error through. Nothing exists yet, so nothing needs cleanup.
            CreatedJob created = target.putJob(
                targetJobId,
                ImportRewrite.toJson(ImportRewrite.jobConfig(jobConfig, targetJobId, inProgress))
            );
            createdJobId = targetJobId;
            try {
                return afterJobCreated(manifest, targetJobId, targetFeedId, created, warnings, jobConfig);
            } catch (Exception e) {
                cleanup(e);
                throw e;
            }
        }

        private ImportJobAction.Response afterJobCreated(
            ImportManifest manifest,
            String targetJobId,
            @Nullable String targetFeedId,
            CreatedJob created,
            List<Warning> warnings,
            Map<String, Object> jobConfig
        ) throws IOException {
            String sourceJobId = manifest.job().jobId();
            String snapshotId = manifest.job().snapshotId();
            if (targetFeedId != null) {
                BundleReader.Entry feedEntry = expect();
                Map<String, Object> feed = ImportRewrite.toMap(feedEntry.content(), feedEntry.name());
                target.putDatafeed(targetFeedId, ImportRewrite.toJson(ImportRewrite.datafeedConfig(feed, targetFeedId, targetJobId)));
                createdDatafeedId = targetFeedId;
            }
            importFilters(manifest, warnings);
            if (snapshotId == null) {
                verifyChecksums();
                target.setCustomSettings(targetJobId, completeMarker(jobConfig, manifest));
                return response(manifest, targetJobId, targetFeedId, target.currentJob(targetJobId), warnings);
            }
            target.ensureStateIndexAndAlias();

            BundleReader.Entry snapshotEntry = expect();
            Map<String, Object> snapshot = ImportRewrite.toMap(snapshotEntry.content(), snapshotEntry.name());
            if (snapshotId.equals(snapshot.get("snapshot_id")) == false || sourceJobId.equals(snapshot.get("job_id")) == false) {
                throw new ImportFailure(
                    "snapshot_matches_manifest",
                    RestStatus.BAD_REQUEST,
                    "snapshot.json holds snapshot [" + snapshot.get("snapshot_id") + "] of job [" + snapshot.get("job_id") + "]."
                );
            }
            if (created.modelMemoryLimitBytes() != null
                && snapshot.get("model_size_stats") instanceof Map<?, ?> stats
                && stats.get("model_bytes") instanceof Number modelBytes) {
                warnings.addAll(ImportChecks.modelSizeWarnings(modelBytes.longValue(), created.modelMemoryLimitBytes()));
            }
            target.writeSnapshot(
                targetJobId,
                ModelSnapshot.documentId(targetJobId, snapshotId),
                ImportRewrite.toJson(ImportRewrite.snapshot(snapshot, targetJobId))
            );

            List<ImportManifest.StateEntry> stateEntries = new ArrayList<>(manifest.job().modelState());
            stateEntries.addAll(manifest.job().categorizerState());
            for (int i = 0; i < stateEntries.size(); i++) {
                BundleReader.Entry state = expect();
                String docId = ImportRewrite.stateDocId(stateEntries.get(i).docId(), sourceJobId, targetJobId);
                target.writeState(docId, new BytesArray(state.content()), i == stateEntries.size() - 1);
            }

            for (int i = 0; i < manifest.job().categoryChunks(); i++) {
                BundleReader.Entry chunk = expect();
                target.writeCategoryDefinitions(targetJobId, ImportRewrite.categoryDefinitions(chunk.content(), chunk.name(), targetJobId));
            }

            verifyChecksums();

            String revertedTo;
            try {
                revertedTo = target.revert(targetJobId, snapshotId);
            } catch (Exception e) {
                throw new ImportFailure("revert_done", RestStatus.INTERNAL_SERVER_ERROR, "the revert failed. " + e.getMessage(), e);
            }
            CurrentJob job = target.currentJob(targetJobId);
            if (snapshotId.equals(revertedTo) == false || snapshotId.equals(job.modelSnapshotId()) == false) {
                throw new ImportFailure(
                    "revert_done",
                    RestStatus.INTERNAL_SERVER_ERROR,
                    "after the revert the job has the snapshot [" + job.modelSnapshotId() + "]. Expected [" + snapshotId + "]."
                );
            }
            target.setCustomSettings(targetJobId, completeMarker(jobConfig, manifest));
            return response(manifest, targetJobId, targetFeedId, job, warnings);
        }

        private void verifyChecksums() throws IOException {
            BundleReader.Entry trailer = expect();
            ImportChecks.checksums(trailer.content(), checksums);
            if (reader.next() != null) {
                throw new ImportFailure("unexpected_entry", RestStatus.BAD_REQUEST, "the bundle has entries after checksums.json.");
            }
            reader.drain();
        }

        private BytesReference completeMarker(Map<String, Object> jobConfig, ImportManifest manifest) throws IOException {
            return ImportRewrite.toJson(
                Map.of("custom_settings", ImportRewrite.customSettingsWithMarker(jobConfig.get("custom_settings"), "complete", manifest))
            );
        }

        /**
         * Creates the filters that do not exist. A filter that exists keeps its items. A job can open only when its filters exist
         * (put job accepts a missing filter, open answers 404).
         */
        private void importFilters(ImportManifest manifest, List<Warning> warnings) {
            for (String filterId : manifest.job().filterIds()) {
                BundleReader.Entry entry = expect();
                Set<String> bundleItems = ImportRewrite.filterItems(ImportRewrite.toMap(entry.content(), entry.name()));
                Set<String> targetItems = target.filterItems(filterId);
                if (targetItems == null && target.putFilter(filterId, new BytesArray(entry.content()))) {
                    continue;
                }
                Warning differs = ImportChecks.filterContentDiffers(
                    filterId,
                    bundleItems,
                    targetItems != null ? targetItems : target.filterItems(filterId)
                );
                if (differs != null) {
                    warnings.add(differs);
                }
            }
        }

        /** The next entry must be the next name the manifest lists. */
        private BundleReader.Entry expect() {
            String name = expected.get(next);
            BundleReader.Entry entry = reader.next();
            if (entry == null) {
                throw new ImportFailure(
                    "bundle_complete",
                    RestStatus.BAD_REQUEST,
                    "the bundle ends before [" + name + "]. The export was cut or the upload is incomplete. Export again."
                );
            }
            if (entry.name().equals(name) == false) {
                Set<String> later = new HashSet<>(expected.subList(next + 1, expected.size()));
                if (later.contains(entry.name())) {
                    throw new ImportFailure("bundle_complete", RestStatus.BAD_REQUEST, "the entry [" + name + "] is missing.");
                }
                throw new ImportFailure(
                    "unexpected_entry",
                    RestStatus.BAD_REQUEST,
                    "the entry [" + entry.name() + "] is not in the manifest, is repeated, or is out of order. Expected [" + name + "]."
                );
            }
            next++;
            if (name.equals(CHECKSUMS) == false) {
                checksums.put(entry.name(), entry.sha256());
            }
            return entry;
        }

        private ImportJobAction.Response response(
            ImportManifest manifest,
            String targetJobId,
            @Nullable String targetFeedId,
            CurrentJob job,
            List<Warning> warnings
        ) {
            String resumeFrom = manifest.job().latestRecordTimeStamp();
            String staleness = null;
            if (resumeFrom != null) {
                long millis = Duration.between(Instant.parse(resumeFrom), manifest.exportTime()).toMillis();
                staleness = TimeValue.timeValueMillis(Math.max(0, millis)).toString();
            }
            JobExportManifest.Source source = manifest.source();
            return new ImportJobAction.Response(
                targetJobId,
                targetFeedId,
                manifest.job().snapshotId(),
                manifest.job().snapshotId() != null,
                job.groups(),
                resumeFrom,
                staleness,
                Map.of(
                    "cluster_uuid",
                    source.clusterUuid(),
                    "es_version",
                    source.esVersion(),
                    "ml_cpp_build",
                    source.mlCppBuild(),
                    "architecture",
                    source.architecture(),
                    "os",
                    source.os()
                ),
                warnings
            );
        }

        /** Deletes the datafeed before the job, because a job with a datafeed cannot be deleted. */
        private void cleanup(Exception cause) {
            if (createdDatafeedId != null) {
                try {
                    target.deleteDatafeed(createdDatafeedId);
                } catch (Exception e) {
                    cause.addSuppressed(e);
                    logger.warn(() -> "[" + createdJobId + "] cannot delete the datafeed of a failed import", e);
                }
            }
            try {
                target.deleteJob(createdJobId);
            } catch (Exception e) {
                cause.addSuppressed(e);
                logger.warn(() -> "[" + createdJobId + "] cannot delete a job of a failed import", e);
            }
        }
    }
}
