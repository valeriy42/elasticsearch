/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.integration;

import org.elasticsearch.client.Request;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.WarningsHandler;
import org.elasticsearch.common.Strings;
import org.elasticsearch.common.hash.MessageDigests;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.test.cluster.ElasticsearchCluster;
import org.elasticsearch.test.cluster.local.distribution.DistributionType;
import org.elasticsearch.test.rest.ESRestTestCase;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xcontent.json.JsonXContent;
import org.junit.After;
import org.junit.ClassRule;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/** Exports a job that holds a real persisted snapshot and checks the streamed zip. */
public class JobExportRestIT extends ESRestTestCase {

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
            Request delete = new Request("DELETE", "/_ml/anomaly_detectors/" + jobId);
            delete.addParameter("force", "true");
            client().performRequest(delete);
        }
        createdJobs.clear();
    }

    public void testExportOfClosedJobVerifiesAndIsAcceptedByPutJob() throws Exception {
        String jobId = "export-it";
        createJob(jobId);
        postDataAndClose(jobId);

        Map<String, byte[]> entries = export(jobId, null);
        List<String> names = new ArrayList<>(entries.keySet());
        assertThat(names.get(0), equalTo("manifest.json"));
        assertThat(names.get(names.size() - 1), equalTo("checksums.json"));

        Map<String, Object> checksums = parse(entries.get("checksums.json"));
        @SuppressWarnings("unchecked")
        Map<String, String> sums = (Map<String, String>) checksums.get("checksums");
        assertThat(sums.size(), equalTo(names.size() - 1));
        for (var entry : sums.entrySet()) {
            assertThat(
                entry.getKey(),
                MessageDigests.toHexString(MessageDigests.sha256().digest(entries.get(entry.getKey()))),
                equalTo(entry.getValue())
            );
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> manifestJob = ((List<Map<String, Object>>) parse(entries.get("manifest.json")).get("jobs")).get(0);
        long modelStateEntries = names.stream().filter(n -> n.startsWith("jobs/" + jobId + "/state/model/")).count();
        assertThat((int) modelStateEntries, equalTo(manifestJob.get("snapshot_doc_count")));
        assertThat(manifestJob.get("job_state"), equalTo("closed"));

        Map<String, Object> jobJson = parse(entries.get("jobs/" + jobId + "/job.json"));
        assertThat(jobJson, not(hasKey("create_time")));
        assertThat(jobJson, not(hasKey("model_snapshot_id")));
        jobJson.put("job_id", "export-it-copy");
        Request put = new Request("PUT", "/_ml/anomaly_detectors/export-it-copy");
        try (XContentBuilder body = JsonXContent.contentBuilder()) {
            put.setJsonEntity(Strings.toString(body.map(jobJson)));
        }
        createdJobs.add("export-it-copy");
        assertThat(client().performRequest(put).getStatusLine().getStatusCode(), equalTo(200));
    }

    public void testNamedSnapshotIsExported() throws Exception {
        String jobId = "export-it-named";
        createJob(jobId);
        postDataAndClose(jobId);
        String snapshotId = currentSnapshotId(jobId);
        assertThat(export(jobId, snapshotId).containsKey("checksums.json"), equalTo(true));
    }

    public void testUnknownJobIsNotFound() throws Exception {
        assertThat(exportStatus("no-such-job", null), equalTo(404));
    }

    public void testUnknownSnapshotIsNotFound() throws Exception {
        String jobId = "export-it-unknown-snapshot";
        createJob(jobId);
        postDataAndClose(jobId);
        assertThat(exportStatus(jobId, "no-such-snapshot"), equalTo(404));
    }

    public void testJobWithoutSnapshotIsNotFound() throws Exception {
        String jobId = "export-it-no-snapshot";
        createJob(jobId);
        assertThat(exportStatus(jobId, null), equalTo(404));
    }

    private void createJob(String jobId) throws IOException {
        createdJobs.add(jobId);
        Request request = new Request("PUT", "/_ml/anomaly_detectors/" + jobId);
        request.setJsonEntity("""
            {
              "analysis_config": {"bucket_span": "1h", "detectors": [{"function": "mean", "field_name": "value"}]},
              "data_description": {"time_field": "time", "time_format": "epoch"}
            }""");
        client().performRequest(request);
    }

    private void postDataAndClose(String jobId) throws IOException {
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
    }

    private String currentSnapshotId(String jobId) throws IOException {
        Response response = client().performRequest(new Request("GET", "/_ml/anomaly_detectors/" + jobId));
        @SuppressWarnings("unchecked")
        var jobs = (List<Map<String, Object>>) entityAsMap(response).get("jobs");
        return (String) jobs.get(0).get("model_snapshot_id");
    }

    private Map<String, byte[]> export(String jobId, String snapshotId) throws IOException {
        Response response = client().performRequest(exportRequest(jobId, snapshotId));
        assertThat(response.getEntity().getContentType().getValue(), equalTo("application/zip"));
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(response.getEntity().getContent())) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String prefix = jobId + "-export/";
                assertTrue(entry.getName(), entry.getName().startsWith(prefix));
                entries.put(entry.getName().substring(prefix.length()), zip.readAllBytes());
            }
        }
        return entries;
    }

    private int exportStatus(String jobId, String snapshotId) throws IOException {
        ResponseException e = expectThrows(ResponseException.class, () -> client().performRequest(exportRequest(jobId, snapshotId)));
        return e.getResponse().getStatusLine().getStatusCode();
    }

    private static Request exportRequest(String jobId, String snapshotId) {
        Request request = new Request("GET", "/_ml/anomaly_detectors/" + jobId + "/_export");
        if (snapshotId != null) {
            request.addParameter("snapshot_id", snapshotId);
        }
        return request;
    }

    private static Map<String, Object> parse(byte[] json) {
        return XContentHelper.convertToMap(XContentType.JSON.xContent(), json, 0, json.length, true);
    }
}
