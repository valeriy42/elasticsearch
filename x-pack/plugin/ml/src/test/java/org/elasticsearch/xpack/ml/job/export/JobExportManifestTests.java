/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;
import org.elasticsearch.xpack.core.ml.job.config.JobState;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

public class JobExportManifestTests extends ESTestCase {

    private static final JobExportManifest.Source SOURCE = new JobExportManifest.Source(
        "uuid-1",
        "9.7.0",
        "abc123def456",
        "c8418adf2a6818",
        "aarch64",
        "linux"
    );

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstJob(Map<String, Object> manifest) {
        return ((List<Map<String, Object>>) manifest.get("jobs")).get(0);
    }

    private static Map<String, Object> build(DatafeedConfig datafeed, List<String> categorizerIds) throws IOException {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        BytesReference bytes = JobExportManifest.build(
            Instant.parse("2026-12-09T17:00:00Z"),
            SOURCE,
            ExportTestFixtures.job("j", "s1", categorizerIds.isEmpty() == false),
            JobState.CLOSED,
            snapshot,
            datafeed,
            snapshot.stateDocumentIds(),
            categorizerIds,
            0,
            0,
            List.of()
        );
        return XContentHelper.convertToMap(bytes, false, XContentType.JSON).v2();
    }

    @SuppressWarnings("unchecked")
    public void testManifestHoldsTheContractFields() throws IOException {
        var manifest = build(null, List.of());
        assertThat(manifest.get("format_version"), equalTo(1));
        assertThat(manifest.get("export_time"), equalTo("2026-12-09T17:00:00Z"));
        assertThat(
            manifest.get("source"),
            equalTo(
                Map.of(
                    "cluster_uuid",
                    "uuid-1",
                    "es_version",
                    "9.7.0",
                    "es_build_hash",
                    "abc123def456",
                    "ml_cpp_build",
                    "c8418adf2a6818",
                    "architecture",
                    "aarch64",
                    "os",
                    "linux"
                )
            )
        );
        var job = firstJob(manifest);
        assertThat(job.get("job_id"), equalTo("j"));
        assertThat(job.get("job_state"), equalTo("closed"));
        assertThat(job.get("snapshot_id"), equalTo("s1"));
        assertThat(job.get("snapshot_timestamp"), equalTo(Instant.ofEpochMilli(1_700_000_000_000L).toString()));
        assertThat(job.get("latest_record_time_stamp"), equalTo(Instant.ofEpochMilli(1_700_000_100_000L).toString()));
        assertThat(job.get("snapshot_doc_count"), equalTo(2));
        assertThat(job.get("categorizer_state_doc_count"), equalTo(0));
        assertThat((List<String>) job.get("filter_ids"), empty());
        assertThat(job, not(hasKey("datafeed")));
        assertThat(job, hasKey("min_version"));
        // No sizes and no checksums: they are not known before the state is read.
        assertThat(
            job.keySet(),
            containsInAnyOrder(
                "job_id",
                "job_state",
                "snapshot_id",
                "snapshot_timestamp",
                "latest_record_time_stamp",
                "min_version",
                "snapshot_doc_count",
                "categorizer_state_doc_count",
                "filter_ids",
                "learned_state",
                "categories",
                "calendar_ids",
                "entries"
            )
        );
        assertThat(job.get("learned_state"), equalTo(true));
        assertThat(job.get("categories"), equalTo(Map.of("count", 0, "chunks", 0)));
        assertThat((List<String>) job.get("calendar_ids"), empty());
    }

    @SuppressWarnings("unchecked")
    public void testJobWithNoSnapshotIsConfigurationOnly() throws IOException {
        BytesReference bytes = JobExportManifest.build(
            Instant.parse("2026-12-09T17:00:00Z"),
            SOURCE,
            ExportTestFixtures.job("j", null, false),
            JobState.CLOSED,
            null,
            null,
            List.of(),
            List.of(),
            0,
            0,
            List.of()
        );
        var job = firstJob(XContentHelper.convertToMap(bytes, false, XContentType.JSON).v2());
        assertThat(job.get("snapshot_id"), nullValue());
        assertThat(job.get("learned_state"), equalTo(false));
        assertThat(job.get("snapshot_doc_count"), equalTo(0));
        assertThat(job, not(hasKey("snapshot_timestamp")));
        assertThat(job, not(hasKey("min_version")));
        assertThat(((Map<String, List<?>>) job.get("entries")).get("model_state"), empty());
    }

    public void testCategoryChunksAndCalendarsAreRecorded() throws IOException {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        BytesReference bytes = JobExportManifest.build(
            Instant.parse("2026-12-09T17:00:00Z"),
            SOURCE,
            ExportTestFixtures.job("j", "s1", true),
            JobState.CLOSED,
            snapshot,
            null,
            snapshot.stateDocumentIds(),
            List.of("j_categorizer_state#1"),
            2500,
            3,
            List.of("holidays")
        );
        var job = firstJob(XContentHelper.convertToMap(bytes, false, XContentType.JSON).v2());
        assertThat(job.get("categories"), equalTo(Map.of("count", 2500, "chunks", 3)));
        assertThat(job.get("calendar_ids"), equalTo(List.of("holidays")));
    }

    @SuppressWarnings("unchecked")
    public void testEntriesListNamesAndDocIds() throws IOException {
        var manifest = build(null, List.of("j_categorizer_state#1"));
        var entries = (Map<String, List<Map<String, String>>>) firstJob(manifest).get("entries");
        assertThat(
            entries.get("model_state"),
            equalTo(
                List.of(
                    Map.of("entry", "state/model/1.json", "doc_id", "j_model_state_s1#1"),
                    Map.of("entry", "state/model/2.json", "doc_id", "j_model_state_s1#2")
                )
            )
        );
        assertThat(
            entries.get("categorizer_state"),
            equalTo(List.of(Map.of("entry", "state/categorizer/1.json", "doc_id", "j_categorizer_state#1")))
        );
        assertThat(firstJob(manifest).get("categorizer_state_doc_count"), equalTo(1));
    }

    @SuppressWarnings("unchecked")
    public void testDatafeedRecordsItsRemoteClusterAliases() throws IOException {
        var datafeed = new DatafeedConfig.Builder("df", "j").setIndices(
            List.of("logs-*", "cluster-A:logs-*", "cluster-B:metrics", "-cluster-A:logs-old", "cluster-A:other")
        ).build();
        var job = firstJob(build(datafeed, List.of()));
        var datafeedEntry = (Map<String, Object>) job.get("datafeed");
        assertThat(datafeedEntry.get("datafeed_id"), equalTo("df"));
        assertThat((List<String>) datafeedEntry.get("remote_clusters"), containsInAnyOrder("cluster-A", "cluster-B"));
    }

    public void testLocalOnlyDatafeedHasNoRemoteClusters() {
        assertThat(JobExportManifest.remoteClusterAliases(List.of("logs-*", "metrics")), empty());
    }

    public void testWildcardAliasIsKeptAsFound() {
        assertThat(JobExportManifest.remoteClusterAliases(List.of("*:logs-*")), equalTo(List.of("*")));
    }
}
