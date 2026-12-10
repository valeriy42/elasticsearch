/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.integration;

import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.InputStreamEntity;
import org.elasticsearch.Build;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.WarningsHandler;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.test.cluster.ElasticsearchCluster;
import org.elasticsearch.test.cluster.local.distribution.DistributionType;
import org.elasticsearch.test.rest.ESRestTestCase;
import org.junit.After;
import org.junit.ClassRule;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * Exports a closed job from the test node and imports the bundle on the same node under another job ID.
 * The cluster runs with assertions on, so a wrong reference count of a request chunk fails the test.
 */
public class JobImportRestIT extends ESRestTestCase {

    @ClassRule
    public static final ElasticsearchCluster cluster = ElasticsearchCluster.local()
        .distribution(DistributionType.DEFAULT)
        .setting("xpack.security.enabled", "false")
        .setting("xpack.license.self_generated.type", "trial")
        .build();

    @Override
    protected String getTestRestCluster() {
        return cluster.getHttpAddresses();
    }

    @Override
    protected Settings restClientSettings() {
        // Starting and stopping native processes can pass the 60 second default on a loaded machine.
        return Settings.builder().put(super.restClientSettings()).put(CLIENT_SOCKET_TIMEOUT, "5m").build();
    }

    private final List<String> createdJobs = new ArrayList<>();

    @After
    public void deleteJobs() throws IOException {
        for (String jobId : createdJobs) {
            try {
                Request delete = new Request("DELETE", "/_ml/anomaly_detectors/" + jobId);
                delete.addParameter("force", "true");
                client().performRequest(delete);
            } catch (ResponseException e) {
                assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(404));
            }
        }
        createdJobs.clear();
    }

    @SuppressWarnings("unchecked")
    public void testImportCreatesAClosedJobWithTheSnapshot() throws Exception {
        String source = "import-it-source";
        byte[] bundle = exportedClosedJob(source);

        Response response = importBundle(bundle, "import-it-copy", false);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
        Map<String, Object> body = entityAsMap(response);
        assertThat(body.get("job_id"), equalTo("import-it-copy"));
        assertThat(body.get("snapshot_id"), equalTo(currentSnapshotId(source)));
        assertThat(body.get("datafeed_id"), nullValue());

        Map<String, Object> job = ((List<Map<String, Object>>) entityAsMap(
            client().performRequest(get("/_ml/anomaly_detectors/import-it-copy"))
        ).get("jobs")).get(0);
        assertThat(job.get("model_snapshot_id"), equalTo(body.get("snapshot_id")));
        Map<String, Object> marker = (Map<String, Object>) ((Map<String, Object>) job.get("custom_settings")).get("portable_import");
        assertThat(marker.get("status"), equalTo("complete"));
        assertThat(marker.get("source_job_id"), equalTo(source));

        Map<String, Object> stats = ((List<Map<String, Object>>) entityAsMap(
            client().performRequest(get("/_ml/anomaly_detectors/import-it-copy/_stats"))
        ).get("jobs")).get(0);
        assertThat(stats.get("state"), equalTo("closed"));

        Map<String, Object> snapshots = entityAsMap(client().performRequest(get("/_ml/anomaly_detectors/import-it-copy/model_snapshots")));
        assertThat(snapshots.get("count"), equalTo(1));
        Map<String, Object> snapshot = ((List<Map<String, Object>>) snapshots.get("model_snapshots")).get(0);
        assertThat(snapshot.get("job_id"), equalTo("import-it-copy"));
    }

    public void testChunkedBodyIsImported() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-chunked-source");
        Request request = new Request("POST", "/_ml/anomaly_detectors/_import");
        request.addParameter("target_job_id", "import-it-chunked-copy");
        // A length of -1 makes the client send the body with chunked transfer encoding.
        request.setEntity(new InputStreamEntity(new ByteArrayInputStream(bundle), -1, ContentType.create("application/zip")));
        createdJobs.add("import-it-chunked-copy");
        assertThat(client().performRequest(request).getStatusLine().getStatusCode(), equalTo(200));
    }

    public void testExistingJobIsAConflict() throws Exception {
        String source = "import-it-conflict";
        byte[] bundle = exportedClosedJob(source);
        ResponseException e = expectThrows(ResponseException.class, () -> importBundle(bundle, null, false));
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(409));
        assertThat(errorBody(e), containsString("job_exists"));
    }

    public void testBundleFromAnotherMinorIsRejectedAndFromAnotherPatchIsImported() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-version");
        ResponseException e = expectThrows(
            ResponseException.class,
            () -> importBundle(withManifestField(bundle, "es_version", "8.19.0"), "import-it-version-copy", false)
        );
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertThat(errorBody(e), containsString("es_version_differs"));
        assertJobDoesNotExist("import-it-version-copy");

        // Same minor, another patch and another build: this passes.
        byte[] patch = withManifestField(withManifestField(bundle, "es_version", Build.current().version().replaceAll("\\.\\d+(-.*)?$", ".99")), "es_build_hash", "0000");
        assertThat(importBundle(patch, "import-it-version-copy", false).getStatusLine().getStatusCode(), equalTo(200));
    }

    public void testSnapshotBelowTheFloorOrAboveTheTargetIsRejectedBeforeAnyWrite() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-minver");
        ResponseException old = expectThrows(
            ResponseException.class,
            () -> importBundle(withManifestField(bundle, "min_version", "8.2.0"), "import-it-minver-copy", false)
        );
        assertThat(old.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertThat(errorBody(old), containsString("snapshot_too_old"));
        assertThat(errorBody(old), containsString("newer model snapshot"));
        ResponseException above = expectThrows(
            ResponseException.class,
            () -> importBundle(withManifestField(bundle, "min_version", "99.0.0"), "import-it-minver-copy", false)
        );
        assertThat(errorBody(above), containsString("snapshot_min_version_above_target"));
        assertJobDoesNotExist("import-it-minver-copy");
        assertNoStateDocuments("import-it-minver-copy");
    }

    /**
     * The same-build parity run of decision Q30. The import must leave the job config, the snapshot document and its
     * model_size_stats as they were, and the imported job must score a replayed span like the source restored to the same snapshot.
     */
    @SuppressWarnings("unchecked")
    public void testImportedJobScoresAReplayedSpanLikeTheRestoredSource() throws Exception {
        String source = "import-it-parity";
        String copy = "import-it-parity-copy";
        byte[] bundle = exportedClosedJob(source);
        assertThat(importBundle(bundle, copy, false).getStatusLine().getStatusCode(), equalTo(200));

        Map<String, Object> sourceJob = comparableJob(source);
        Map<String, Object> copyJob = comparableJob(copy);
        assertThat(copyJob.toString().replace(copy, source), equalTo(sourceJob.toString()));
        List<Map<String, Object>> snapshots = (List<Map<String, Object>>) entityAsMap(
            client().performRequest(get("/_ml/anomaly_detectors/" + source + "/model_snapshots"))
        ).get("model_snapshots");
        List<Map<String, Object>> copied = (List<Map<String, Object>>) entityAsMap(
            client().performRequest(get("/_ml/anomaly_detectors/" + copy + "/model_snapshots"))
        ).get("model_snapshots");
        assertThat(copied.size(), equalTo(1));
        assertThat(copied.get(0).toString().replace(copy, source), equalTo(snapshots.get(0).toString()));

        // The reference: the source restored to the exported snapshot, with the results after it deleted, as the import does.
        Request revert = new Request("POST", "/_ml/anomaly_detectors/" + source + "/model_snapshots/" + snapshots.get(0).get("snapshot_id") + "/_revert");
        revert.setJsonEntity("{\"delete_intervening_results\": true}");
        client().performRequest(revert);
        List<Object> expected = replayedScores(source);
        assertThat(expected.isEmpty(), equalTo(false));
        assertThat(replayedScores(copy), equalTo(expected));
    }

    private Map<String, Object> comparableJob(String jobId) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> job = new java.util.TreeMap<>(
            ((List<Map<String, Object>>) entityAsMap(client().performRequest(get("/_ml/anomaly_detectors/" + jobId))).get("jobs")).get(0)
        );
        for (String serverAssigned : List.of("job_id", "create_time", "finished_time", "job_version", "custom_settings")) {
            job.remove(serverAssigned);
        }
        return job;
    }

    /** Opens the job, posts 48 more hourly values with one spike, closes it and returns the bucket scores of that span. */
    @SuppressWarnings("unchecked")
    private List<Object> replayedScores(String jobId) throws IOException {
        long start = 1_700_000_000L + 200 * 3600L;
        client().performRequest(new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_open"));
        StringBuilder data = new StringBuilder();
        for (int hour = 200; hour < 248; hour++) {
            data.append("{\"time\":").append(1_700_000_000L + hour * 3600L).append(",\"value\":").append(hour == 230 ? 100 : 10 + hour % 7).append("}\n");
        }
        Request post = new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_data");
        post.setJsonEntity(data.toString());
        post.setOptions(RequestOptions.DEFAULT.toBuilder().setWarningsHandler(WarningsHandler.PERMISSIVE));
        client().performRequest(post);
        client().performRequest(new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_close"));
        Request buckets = new Request("GET", "/_ml/anomaly_detectors/" + jobId + "/results/buckets");
        buckets.setJsonEntity("{\"start\": \"" + start * 1000 + "\", \"sort\": \"timestamp\", \"desc\": false, \"page\": {\"size\": 1000}}");
        List<Object> scores = new ArrayList<>();
        for (Map<String, Object> bucket : (List<Map<String, Object>>) entityAsMap(client().performRequest(buckets)).get("buckets")) {
            scores.add(bucket.get("timestamp") + ":" + bucket.get("anomaly_score"));
        }
        return scores;
    }

    public void testCutBundleIsRejectedAndLeavesNoJob() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-cut");
        byte[] cut = Arrays.copyOf(bundle, bundle.length * 2 / 3);
        ResponseException e = expectThrows(ResponseException.class, () -> importBundle(cut, "import-it-cut-copy", false));
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertJobDoesNotExist("import-it-cut-copy");
    }

    public void testUnparsableJobConfigNamesTheCheck() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-config");
        byte[] job = "{\"analysis_config\":{\"detectors\":[{\"function\":\"mean\",\"no_such_field\":1}]}}".getBytes(StandardCharsets.UTF_8);
        ResponseException e = expectThrows(
            ResponseException.class,
            () -> importBundle(replaceEntry(bundle, "/job.json", job), "import-it-config-copy", false)
        );
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertThat(errorBody(e), containsString("job_config_valid"));
        assertJobDoesNotExist("import-it-config-copy");
    }

    public void testChecksumFailureAfterTheStateWritesLeavesNoStateDocuments() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-sum");
        String zeros = "0".repeat(64);
        byte[] checksums = new String(entryOf(bundle, "/checksums.json"), StandardCharsets.UTF_8).replaceAll("[0-9a-f]{64}", zeros)
            .getBytes(StandardCharsets.UTF_8);
        ResponseException e = expectThrows(
            ResponseException.class,
            () -> importBundle(replaceEntry(bundle, "/checksums.json", checksums), "import-it-sum-copy", false)
        );
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertThat(errorBody(e), containsString("checksums_match"));
        assertJobDoesNotExist("import-it-sum-copy");
        assertNoStateDocuments("import-it-sum-copy");
    }

    public void testRemotePrefixIsNotSupported() throws Exception {
        byte[] bundle = exportedClosedJob("import-it-prefix");
        ResponseException e = expectThrows(ResponseException.class, () -> importBundle(bundle, "import-it-prefix-copy", true));
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(400));
        assertThat(errorBody(e), containsString("remote_prefix_unsupported"));
    }

    private Response importBundle(byte[] bundle, String targetJobId, boolean withRemotePrefix) throws IOException {
        Request request = new Request("POST", "/_ml/anomaly_detectors/_import");
        if (targetJobId != null) {
            request.addParameter("target_job_id", targetJobId);
            createdJobs.add(targetJobId);
        }
        if (withRemotePrefix) {
            request.addParameter("remove_remote_cluster_prefix", "cluster-A");
        }
        request.setEntity(new ByteArrayEntity(bundle, ContentType.create("application/zip")));
        return client().performRequest(request);
    }

    private void assertNoStateDocuments(String jobId) throws IOException {
        client().performRequest(new Request("POST", "/.ml-state-*/_refresh?expand_wildcards=all"));
        Request search = new Request("GET", "/.ml-state-*/_search?size=1000&_source=false&expand_wildcards=all");
        List<?> hits = (List<?>) ((Map<?, ?>) entityAsMap(client().performRequest(search)).get("hits")).get("hits");
        for (Object hit : hits) {
            assertFalse(
                "state document of a failed import is left: " + hit,
                ((Map<?, ?>) hit).get("_id").toString().startsWith(jobId + "_")
            );
        }
    }

    private void assertJobDoesNotExist(String jobId) {
        ResponseException e = expectThrows(ResponseException.class, () -> client().performRequest(get("/_ml/anomaly_detectors/" + jobId)));
        assertThat(e.getResponse().getStatusLine().getStatusCode(), equalTo(404));
    }

    private static String errorBody(ResponseException e) throws IOException {
        return new String(e.getResponse().getEntity().getContent().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Request get(String path) {
        return new Request("GET", path);
    }

    private byte[] exportedClosedJob(String jobId) throws IOException {
        createdJobs.add(jobId);
        Request create = new Request("PUT", "/_ml/anomaly_detectors/" + jobId);
        create.setJsonEntity("""
            {
              "description": "source job",
              "analysis_config": {"bucket_span": "1h", "detectors": [{"function": "mean", "field_name": "value"}]},
              "data_description": {"time_field": "time", "time_format": "epoch"}
            }""");
        client().performRequest(create);
        client().performRequest(new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_open"));
        StringBuilder data = new StringBuilder();
        for (int hour = 0; hour < 200; hour++) {
            data.append("{\"time\":").append(1_700_000_000L + hour * 3600L).append(",\"value\":").append(10 + hour % 7).append("}\n");
        }
        Request post = new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_data");
        post.setJsonEntity(data.toString());
        // Posting data without a datafeed returns a deprecation warning.
        post.setOptions(RequestOptions.DEFAULT.toBuilder().setWarningsHandler(WarningsHandler.PERMISSIVE));
        client().performRequest(post);
        client().performRequest(new Request("POST", "/_ml/anomaly_detectors/" + jobId + "/_close"));
        Response export = client().performRequest(get("/_ml/anomaly_detectors/" + jobId + "/_export"));
        return export.getEntity().getContent().readAllBytes();
    }

    private String currentSnapshotId(String jobId) throws IOException {
        @SuppressWarnings("unchecked")
        var jobs = (List<Map<String, Object>>) entityAsMap(client().performRequest(get("/_ml/anomaly_detectors/" + jobId))).get("jobs");
        return (String) jobs.get(0).get("model_snapshot_id");
    }

    /** Replaces a string field of the manifest and keeps the manifest checksum in {@code checksums.json} right. */
    private static byte[] withManifestField(byte[] zip, String field, String value) throws Exception {
        String manifest = new String(entryOf(zip, "/manifest.json"), StandardCharsets.UTF_8);
        byte[] changed = manifest.replaceAll("\"" + field + "\":\"[^\"]*\"", "\"" + field + "\":\"" + value + "\"")
            .getBytes(StandardCharsets.UTF_8);
        String sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(changed));
        String checksums = new String(entryOf(zip, "/checksums.json"), StandardCharsets.UTF_8).replaceAll(
            "(\"manifest.json\":\")[0-9a-f]{64}",
            "$1" + sum
        );
        return replaceEntry(replaceManifest(zip, changed), "/checksums.json", checksums.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] entryOf(byte[] zip, String nameSuffix) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.getName().endsWith(nameSuffix)) {
                    return in.readAllBytes();
                }
            }
        }
        throw new AssertionError("no " + nameSuffix + " in the bundle");
    }

    private static byte[] replaceManifest(byte[] zip, byte[] manifest) throws IOException {
        return replaceEntry(zip, "/manifest.json", manifest);
    }

    private static byte[] replaceEntry(byte[] zip, String nameSuffix, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip)); ZipOutputStream result = new ZipOutputStream(out)) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                result.putNextEntry(new ZipEntry(entry.getName()));
                result.write(entry.getName().endsWith(nameSuffix) ? content : in.readAllBytes());
                result.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
