/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

public class JobImporterTests extends ESTestCase {

    /** Records the writes in order. Reads are not recorded. */
    static class FakeTarget implements JobImporter.Target {
        boolean keepState = true;
        long stateBytes;
        final List<String> calls = new ArrayList<>();
        final Map<String, byte[]> written = new java.util.HashMap<>();
        final Set<String> existingJobs = new HashSet<>();
        final Set<String> existingDatafeeds = new HashSet<>();
        /** The filters of the target cluster, filter ID to items. */
        final Map<String, Set<String>> filters = new java.util.HashMap<>();
        boolean loseFilterRace;
        final List<Map<String, Object>> categoryDefinitions = new ArrayList<>();
        Set<String> registeredRemotes = Set.of("cluster-A");
        JobExportManifest.Source local = new JobExportManifest.Source("uuid-2", "9.7.0", "hash-1", "ml-1", "amd64", "linux");
        RuntimeException putJobFailure;
        RuntimeException revertFailure;
        RuntimeException deleteDatafeedFailure;
        String revertedTo = TestBundle.SNAPSHOT;
        String currentSnapshot = TestBundle.SNAPSHOT;
        Long modelMemoryLimitBytes = 1L << 30;
        String putJobConfig;
        String putDatafeedConfig;
        String snapshotDoc;
        String customSettingsUpdate;

        @Override
        public JobExportManifest.Source localSource() {
            return local;
        }

        @Override
        public boolean jobExists(String jobId) {
            return existingJobs.contains(jobId);
        }

        @Override
        public boolean datafeedExists(String datafeedId) {
            return existingDatafeeds.contains(datafeedId);
        }

        @Override
        public Set<String> filterItems(String filterId) {
            return filters.get(filterId);
        }

        @Override
        public boolean putFilter(String filterId, BytesReference config) {
            if (loseFilterRace) {
                // A parallel import created the filter with other items between the check and the put.
                filters.put(filterId, Set.of("c.com"));
                return false;
            }
            calls.add("putFilter:" + filterId);
            filters.put(filterId, Set.of("a.com", "b.com"));
            return true;
        }

        @Override
        public void writeCategoryDefinitions(String jobId, List<Map<String, Object>> definitions) {
            calls.add("writeCategoryDefinitions:" + jobId + ":" + definitions.size());
            categoryDefinitions.addAll(definitions);
        }

        @Override
        public boolean isRemoteClusterRegistered(String alias) {
            return registeredRemotes.contains(alias);
        }

        @Override
        public JobImporter.CreatedJob putJob(String jobId, BytesReference config) {
            if (putJobFailure != null) {
                throw putJobFailure;
            }
            calls.add("putJob:" + jobId);
            putJobConfig = config.utf8ToString();
            return new JobImporter.CreatedJob(modelMemoryLimitBytes);
        }

        @Override
        public void putDatafeed(String datafeedId, BytesReference config) {
            calls.add("putDatafeed:" + datafeedId);
            putDatafeedConfig = config.utf8ToString();
        }

        @Override
        public void ensureStateIndexAndAlias() {
            calls.add("ensureStateIndexAndAlias");
        }

        @Override
        public void writeSnapshot(String jobId, String docId, BytesReference source) {
            calls.add("writeSnapshot:" + docId);
            snapshotDoc = source.utf8ToString();
        }

        @Override
        public void writeState(String docId, BytesReference source, boolean refresh) {
            calls.add("writeState:" + docId + ":" + refresh);
            stateBytes += source.length();
            if (keepState) {
                written.put(docId, BytesReference.toBytes(source));
            }
        }

        @Override
        public String revert(String jobId, String snapshotId) {
            if (revertFailure != null) {
                throw revertFailure;
            }
            calls.add("revert:" + jobId + ":" + snapshotId);
            return revertedTo;
        }

        @Override
        public JobImporter.CurrentJob currentJob(String jobId) {
            return new JobImporter.CurrentJob(currentSnapshot, List.of("g1"));
        }

        @Override
        public void setCustomSettings(String jobId, BytesReference update) {
            calls.add("setCustomSettings:" + jobId);
            customSettingsUpdate = update.utf8ToString();
        }

        @Override
        public void deleteDatafeed(String datafeedId) {
            calls.add("deleteDatafeed:" + datafeedId);
            if (deleteDatafeedFailure != null) {
                throw deleteDatafeedFailure;
            }
        }

        @Override
        public void deleteJob(String jobId) {
            calls.add("deleteJob:" + jobId);
        }
    }

    private final FakeTarget target = new FakeTarget();

    private ImportJobAction.Response run(TestBundle bundle, String targetJobId) throws IOException {
        return new JobImporter(target).run(new ByteArrayInputStream(bundle.zip()), targetJobId);
    }

    private ImportFailure fails(TestBundle bundle, String targetJobId) {
        return expectThrows(ImportFailure.class, () -> run(bundle, targetJobId));
    }

    private static Map<String, Object> json(String text) {
        return XContentHelper.convertToMap(XContentType.JSON.xContent(), text, false);
    }

    public void testWritesFollowTheContractOrder() throws IOException {
        ImportJobAction.Response response = run(new TestBundle(false, true, 2), null);
        assertThat(
            target.calls,
            contains(
                "putJob:src-job",
                "putDatafeed:datafeed-src-job",
                "ensureStateIndexAndAlias",
                "writeSnapshot:src-job_model_snapshot_s1",
                "writeState:src-job_model_state_s1#1:false",
                "writeState:src-job_model_state_s1#2:true",
                "revert:src-job:s1",
                "setCustomSettings:src-job"
            )
        );
        assertThat(response.getJobId(), equalTo("src-job"));
        assertThat(response.getDatafeedId(), equalTo("datafeed-src-job"));
        assertThat(response.getSnapshotId(), equalTo("s1"));
        Map<String, Object> body = json(org.elasticsearch.common.Strings.toString(response));
        assertThat(body.get("resume_from"), equalTo("2026-02-01T23:55:00Z"));
        assertThat(body.get("staleness_window"), equalTo("6h"));
        assertThat(body.get("groups"), equalTo(List.of("g1")));
    }

    public void testWarningsForPlatformAndRemoteAlias() throws IOException {
        target.registeredRemotes = Set.of();
        target.local = new JobExportManifest.Source("uuid-2", "9.7.0", "hash-1", "ml-1", "aarch64", "macos");
        ImportJobAction.Response response = run(new TestBundle(false, true, 1), null);
        assertThat(
            response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(),
            contains("platform_differs", "remote_cluster_not_connected")
        );
    }

    public void testModelSizeAboveTheLimitIsAWarningNotAFailure() throws IOException {
        target.modelMemoryLimitBytes = 10L;
        ImportJobAction.Response response = run(new TestBundle(false, false, 1), null);
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), hasItem("model_bytes_above_limit"));
    }

    public void testRenameRewritesIdsAndKeepsStateBodies() throws IOException {
        TestBundle bundle = new TestBundle(true, true, 2);
        ImportJobAction.Response response = run(bundle, "copy");
        assertThat(response.getJobId(), equalTo("copy"));
        assertThat(response.getDatafeedId(), equalTo("datafeed-copy"));
        assertThat(
            target.calls,
            contains(
                "putJob:copy",
                "putDatafeed:datafeed-copy",
                "ensureStateIndexAndAlias",
                "writeSnapshot:copy_model_snapshot_s1",
                "writeState:copy_model_state_s1#1:false",
                "writeState:copy_model_state_s1#2:false",
                "writeState:copy_categorizer_state#1:true",
                "revert:copy:s1",
                "setCustomSettings:copy"
            )
        );
        Map<String, Object> snapshot = json(target.snapshotDoc);
        assertThat(snapshot.get("job_id"), equalTo("copy"));
        assertThat(((Map<?, ?>) snapshot.get("model_size_stats")).get("job_id"), equalTo("copy"));
        assertThat(((Map<?, ?>) snapshot.get("quantiles")).get("job_id"), equalTo("copy"));
        assertThat(((Map<?, ?>) snapshot.get("quantiles")).get("quantile_state"), equalTo("q"));
        assertThat(target.written.get("copy_model_state_s1#2"), equalTo(bundle.entries.get(bundle.name("state/model/2.json"))));
        assertThat(target.written.get("copy_categorizer_state#1"), equalTo(bundle.entries.get(bundle.name("state/categorizer/1.json"))));
        assertThat(json(target.putJobConfig).get("job_id"), equalTo("copy"));
        Map<String, Object> feed = json(target.putDatafeedConfig);
        assertThat(feed.get("job_id"), equalTo("copy"));
        assertThat(feed.get("datafeed_id"), equalTo("datafeed-copy"));
        assertThat(feed.get("query_delay"), equalTo("90s"));
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), hasItem("job_id_in_free_text"));
    }

    public void testMarkerIsInProgressAtCreationAndCompleteAtTheEnd() throws IOException {
        run(new TestBundle(false, false, 1), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> created = (Map<String, Object>) ((Map<String, Object>) json(target.putJobConfig).get("custom_settings")).get(
            "portable_import"
        );
        assertThat(created.get("status"), equalTo("in_progress"));
        assertThat(created.get("source_cluster_uuid"), equalTo("uuid-1"));
        assertThat(created.get("source_job_id"), equalTo("src-job"));
        assertThat(created.get("snapshot_id"), equalTo("s1"));
        assertThat(created.get("export_time"), equalTo("2026-02-02T05:55:00Z"));
        assertThat(created.get("es_version"), equalTo("9.7.0"));
        @SuppressWarnings("unchecked")
        Map<String, Object> done = (Map<String, Object>) ((Map<String, Object>) json(target.customSettingsUpdate).get("custom_settings"))
            .get("portable_import");
        assertThat(done.get("status"), equalTo("complete"));
        assertThat(((Map<?, ?>) json(target.customSettingsUpdate).get("custom_settings")).get("owner"), equalTo("me"));
    }

    public void testExistingJobIsRejectedBeforeAnyWrite() {
        target.existingJobs.add("src-job");
        ImportFailure e = fails(new TestBundle(false, false, 1), null);
        assertThat(e.check(), equalTo("job_exists"));
        assertThat(e.status(), equalTo(RestStatus.CONFLICT));
        assertThat(target.calls, empty());
    }

    public void testExistingDatafeedIsRejectedBeforeAnyWrite() {
        target.existingDatafeeds.add("datafeed-copy");
        ImportFailure e = fails(new TestBundle(false, true, 1), "copy");
        assertThat(e.check(), equalTo("datafeed_exists"));
        assertThat(e.status(), equalTo(RestStatus.CONFLICT));
        assertThat(target.calls, empty());
    }

    public void testBuildMismatchIsRejectedBeforeAnyWrite() {
        target.local = new JobExportManifest.Source("uuid-2", "9.7.0", "other-hash", "ml-1", "amd64", "linux");
        ImportFailure e = fails(new TestBundle(false, false, 1), null);
        assertThat(e.check(), equalTo("same_build"));
        assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(target.calls, empty());
    }

    public void testMissingFilterIsCreatedFromTheBundleAfterPutJob() throws IOException {
        ImportJobAction.Response response = run(new TestBundle(false, false, 1, "hash-1", "amd64", "linux", "[\"safe_domains\"]"), null);
        assertThat(target.calls.subList(0, 2), contains("putJob:src-job", "putFilter:safe_domains"));
        assertThat(response.getWarnings(), empty());
    }

    public void testFilterWithTheSameItemsIsNotWrittenAndNotWarned() throws IOException {
        target.filters.put("safe_domains", Set.of("b.com", "a.com"));
        ImportJobAction.Response response = run(new TestBundle(false, false, 1, "hash-1", "amd64", "linux", "[\"safe_domains\"]"), null);
        assertThat(target.calls, not(hasItem("putFilter:safe_domains")));
        assertThat(response.getWarnings(), empty());
    }

    public void testFilterWithOtherItemsKeepsTheTargetFilterAndWarns() throws IOException {
        target.filters.put("safe_domains", Set.of("a.com", "z.com"));
        ImportJobAction.Response response = run(new TestBundle(false, false, 1, "hash-1", "amd64", "linux", "[\"safe_domains\"]"), null);
        assertThat(target.calls, not(hasItem("putFilter:safe_domains")));
        assertThat(target.filters.get("safe_domains"), equalTo(Set.of("a.com", "z.com")));
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), contains("filter_content_differs"));
        assertThat(response.getWarnings().get(0).message(), containsString("1 items that it lacks and it has 1 items"));
    }

    public void testFilterCreatedByAParallelImportIsComparedNotFailed() throws IOException {
        target.loseFilterRace = true;
        ImportJobAction.Response response = run(new TestBundle(false, false, 1, "hash-1", "amd64", "linux", "[\"safe_domains\"]"), null);
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), contains("filter_content_differs"));
    }

    public void testCategoryDefinitionsAreWrittenWithTheTargetJobIdBeforeTheChecksums() throws IOException {
        ImportJobAction.Response response = run(new TestBundle(true, false, 1).withCategoryChunks(2, 3), "copy");
        assertThat(
            target.calls.subList(target.calls.size() - 4, target.calls.size()),
            contains("writeCategoryDefinitions:copy:3", "writeCategoryDefinitions:copy:3", "revert:copy:s1", "setCustomSettings:copy")
        );
        assertThat(target.categoryDefinitions.size(), equalTo(6));
        assertThat(target.categoryDefinitions.stream().map(d -> d.get("job_id")).distinct().toList(), contains("copy"));
        assertThat(target.categoryDefinitions.get(5).get("category_id"), equalTo(6));
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), contains("job_id_in_free_text"));
    }

    public void testChangedCategoryChunkFailsTheChecksumAndCleansUp() {
        TestBundle bundle = new TestBundle(true, false, 1).withCategoryChunks(1, 2);
        bundle.entries.put("jobs/src-job/categories/1.json", "{\"category_id\":1}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Checksums were written for the original chunk, so the changed chunk must be detected.
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("checksums_match"));
        assertThat(target.calls, hasItem("deleteJob:src-job"));
    }

    public void testCalendarsOfTheSourceJobAreAWarning() throws IOException {
        ImportJobAction.Response response = run(new TestBundle(false, false, 1).withCalendars("[\"holidays\",\"maintenance\"]"), null);
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), contains("calendars_not_moved"));
        assertThat(response.getWarnings().get(0).message(), containsString("holidays"));
    }

    public void testConfigOnlyJobRunsStepsOneTwoAndSevenWithAWarning() throws IOException {
        ImportJobAction.Response response = run(TestBundle.configOnly(true), null);
        assertThat(target.calls, contains("putJob:src-job", "putDatafeed:datafeed-src-job", "setCustomSettings:src-job"));
        assertThat(response.getSnapshotId(), nullValue());
        assertThat(response.hasLearnedState(), equalTo(false));
        assertThat(response.getWarnings().stream().map(ImportJobAction.Warning::check).toList(), contains("no_learned_state"));
        Map<String, Object> body = json(org.elasticsearch.common.Strings.toString(response));
        assertThat(body.get("resume_from"), nullValue());
        assertThat(body.get("staleness_window"), nullValue());
        assertThat(body.get("learned_state"), equalTo(false));
    }

    public void testConfigOnlyJobWithStateEntriesIsRejectedBeforeAnyWrite() {
        TestBundle bundle = TestBundle.configOnly(false);
        String manifest = new String(bundle.entries.get("manifest.json"), java.nio.charset.StandardCharsets.UTF_8).replace(
            "\"model_state\":[]",
            "\"model_state\":[{\"entry\":\"state/model/1.json\",\"doc_id\":\"src-job_model_state_s1#1\"}]"
        );
        bundle.entries.put("manifest.json", manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bundle.withChecksums();
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("entry_counts"));
        assertThat(target.calls, empty());
    }

    public void testInvalidTargetJobIdIsRejectedBeforeAnyWrite() {
        ImportFailure e = fails(new TestBundle(false, false, 1), "Not Valid*");
        assertThat(e.check(), equalTo("job_config_valid"));
        assertThat(target.calls, empty());
    }

    public void testCategorizationWithoutStateIsRejectedBeforeAnyWrite() {
        TestBundle bundle = new TestBundle(true, false, 1);
        // Remove the state from the manifest as well, so only the categorizer check applies.
        String manifest = new String(bundle.entries.get("manifest.json"), java.nio.charset.StandardCharsets.UTF_8).replace(
            "\"categorizer_state_doc_count\":1",
            "\"categorizer_state_doc_count\":0"
        ).replaceAll("\"categorizer_state\":\\[.*?\\]", "\"categorizer_state\":[]");
        bundle.entries.put("manifest.json", manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bundle.entries.remove(bundle.name("state/categorizer/1.json"));
        bundle.withChecksums();
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("categorizer_state_required"));
        assertThat(target.calls, empty());
    }

    public void testManifestCountsMustMatchTheEntryList() {
        TestBundle bundle = new TestBundle(false, false, 2);
        String manifest = new String(bundle.entries.get("manifest.json"), java.nio.charset.StandardCharsets.UTF_8).replace(
            "\"snapshot_doc_count\":2",
            "\"snapshot_doc_count\":3"
        );
        bundle.entries.put("manifest.json", manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bundle.withChecksums();
        assertThat(fails(bundle, null).check(), equalTo("entry_counts"));
        assertThat(target.calls, empty());
    }

    public void testUnsupportedFormatVersion() {
        TestBundle bundle = new TestBundle(false, false, 1);
        String manifest = new String(bundle.entries.get("manifest.json"), java.nio.charset.StandardCharsets.UTF_8).replace(
            "\"format_version\":1",
            "\"format_version\":2"
        );
        bundle.entries.put("manifest.json", manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(fails(bundle, null).check(), equalTo("format_version"));
    }

    public void testPutJobErrorPassesThroughAndNothingIsDeleted() {
        target.putJobFailure = new IllegalArgumentException("detector is not valid");
        IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> run(new TestBundle(false, true, 1), null));
        assertThat(e.getMessage(), equalTo("detector is not valid"));
        assertThat(target.calls, empty());
    }

    public void testBundleWithoutChecksumsDeletesDatafeedThenJob() {
        TestBundle bundle = new TestBundle(false, true, 2);
        bundle.entries.remove("checksums.json");
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("bundle_complete"));
        assertThat(
            target.calls.subList(target.calls.size() - 2, target.calls.size()),
            contains("deleteDatafeed:datafeed-src-job", "deleteJob:src-job")
        );
        assertThat(target.calls, not(hasItem("revert:src-job:s1")));
    }

    public void testMissingStateEntryIsABundleThatIsNotComplete() {
        TestBundle bundle = new TestBundle(false, false, 2);
        bundle.entries.remove(bundle.name("state/model/2.json"));
        bundle.withChecksums();
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("bundle_complete"));
        assertThat(target.calls.get(target.calls.size() - 1), equalTo("deleteJob:src-job"));
    }

    public void testChangedEntryFailsTheChecksumAfterTheWritesAndBeforeTheRevert() {
        TestBundle bundle = new TestBundle(false, true, 2);
        bundle.entries.put(
            bundle.name("state/model/2.json"),
            "{\"compressed\":[\"changed\"]}".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("checksums_match"));
        assertThat(target.calls, hasItem("writeState:src-job_model_state_s1#2:true"));
        assertThat(
            target.calls,
            contains(
                "putJob:src-job",
                "putDatafeed:datafeed-src-job",
                "ensureStateIndexAndAlias",
                "writeSnapshot:src-job_model_snapshot_s1",
                "writeState:src-job_model_state_s1#1:false",
                "writeState:src-job_model_state_s1#2:true",
                "deleteDatafeed:datafeed-src-job",
                "deleteJob:src-job"
            )
        );
    }

    public void testEntryWithoutChecksumFailsCoverage() {
        TestBundle bundle = new TestBundle(false, false, 1);
        bundle.entries.put(
            "checksums.json",
            "{\"algorithm\":\"SHA-256\",\"checksums\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
        assertThat(fails(bundle, null).check(), equalTo("checksums_cover_entries"));
    }

    public void testEntryOutOfOrderIsUnexpected() {
        TestBundle bundle = new TestBundle(false, false, 1);
        // Read order is manifest, job, snapshot. Move the job entry behind the snapshot.
        byte[] job = bundle.entries.remove(bundle.name("job.json"));
        byte[] snapshot = bundle.entries.remove(bundle.name("snapshot.json"));
        byte[] checksums = bundle.entries.remove("checksums.json");
        bundle.entries.put(bundle.name("snapshot.json"), snapshot);
        bundle.entries.put(bundle.name("job.json"), job);
        bundle.entries.put("checksums.json", checksums);
        assertThat(fails(bundle, null).check(), equalTo("bundle_complete"));
        assertThat(target.calls, empty());
    }

    public void testEntryThatTheManifestDoesNotListIsUnexpected() {
        TestBundle bundle = new TestBundle(false, false, 1);
        bundle.entries.put(bundle.name("state/model/9.json"), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Put the extra entry before the checksums, which the helper then covers.
        bundle.withChecksums();
        assertThat(fails(bundle, null).check(), equalTo("unexpected_entry"));
    }

    public void testRevertFailureIsRevertDoneAndTheJobIsDeleted() {
        target.revertFailure = new IllegalStateException("snapshot is gone");
        ImportFailure e = fails(new TestBundle(false, false, 1), null);
        assertThat(e.check(), equalTo("revert_done"));
        assertThat(e.status(), equalTo(RestStatus.INTERNAL_SERVER_ERROR));
        assertThat(target.calls.get(target.calls.size() - 1), equalTo("deleteJob:src-job"));
    }

    public void testRevertToAnotherSnapshotIsRevertDone() {
        target.currentSnapshot = "other";
        ImportFailure e = fails(new TestBundle(false, false, 1), null);
        assertThat(e.check(), equalTo("revert_done"));
        assertThat(target.calls, not(hasItem("setCustomSettings:src-job")));
        assertThat(target.calls.get(target.calls.size() - 1), equalTo("deleteJob:src-job"));
    }

    public void testFailedDatafeedDeleteDoesNotStopTheJobDelete() {
        target.deleteDatafeedFailure = new IllegalStateException("cannot delete datafeed");
        TestBundle bundle = new TestBundle(false, true, 1);
        bundle.entries.remove("checksums.json");
        ImportFailure e = fails(bundle, null);
        assertThat(e.check(), equalTo("bundle_complete"));
        assertThat(e.getSuppressed(), org.hamcrest.Matchers.arrayWithSize(1));
        assertThat(target.calls.get(target.calls.size() - 1), equalTo("deleteJob:src-job"));
    }

    public void testBytesThatAreNoZipAreNotABundle() {
        ImportFailure e = expectThrows(
            ImportFailure.class,
            () -> new JobImporter(target).run(new ByteArrayInputStream(randomByteArrayOfLength(64)), null)
        );
        assertThat(e.check(), equalTo("manifest"));
        assertThat(target.calls, hasSize(0));
    }
}
