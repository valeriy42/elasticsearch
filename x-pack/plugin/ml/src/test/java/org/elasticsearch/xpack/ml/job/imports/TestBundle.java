/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds a zip bundle with the layout of the export. Tests change {@link #entries} before they call {@link #zip}. */
final class TestBundle {

    static final String SOURCE_JOB = "src-job";
    static final String SNAPSHOT = "s1";
    static final String PREFIX = SOURCE_JOB + "-export/";

    /** Entry name relative to the bundle root, in bundle order. */
    final Map<String, byte[]> entries = new LinkedHashMap<>();
    final boolean categorization;
    final boolean datafeed;

    TestBundle(boolean categorization, boolean datafeed, int modelDocs) {
        this(categorization, datafeed, modelDocs, "hash-1", "x86_64", "linux", "[]");
    }

    TestBundle(boolean categorization, boolean datafeed, int modelDocs, String esBuildHash, String arch, String os, String filterIds) {
        this.categorization = categorization;
        this.datafeed = datafeed;
        String base = "jobs/" + SOURCE_JOB + "/";
        StringBuilder model = new StringBuilder();
        for (int i = 1; i <= modelDocs; i++) {
            model.append(i > 1 ? "," : "")
                .append(
                    "{\"entry\":\"state/model/" + i + ".json\",\"doc_id\":\"" + SOURCE_JOB + "_model_state_" + SNAPSHOT + "#" + i + "\"}"
                );
        }
        String filterEntries = "";
        java.util.regex.Matcher filterMatcher = java.util.regex.Pattern.compile("\"([^\"]+)\"").matcher(filterIds);
        List<String> filters = new java.util.ArrayList<>();
        while (filterMatcher.find()) {
            filters.add(filterMatcher.group(1));
        }
        String cat = categorization ? "{\"entry\":\"state/categorizer/1.json\",\"doc_id\":\"" + SOURCE_JOB + "_categorizer_state#1\"}" : "";
        String feed = datafeed ? ",\"datafeed\":{\"datafeed_id\":\"datafeed-" + SOURCE_JOB + "\",\"remote_clusters\":[\"cluster-A\"]}" : "";
        entries.put(
            "manifest.json",
            String.format(Locale.ROOT, """
                {"format_version":1,"export_time":"2026-02-02T05:55:00Z",
                 "source":{"cluster_uuid":"uuid-1","es_version":"9.7.0","es_build_hash":"%s","ml_cpp_build":"ml-1",
                 "architecture":"%s","os":"%s"},
                 "jobs":[{"job_id":"%s","job_state":"closed","snapshot_id":"%s","snapshot_timestamp":"2026-02-01T23:55:00Z",
                 "latest_record_time_stamp":"2026-02-01T23:55:00Z","min_version":"9.7.0","snapshot_doc_count":%d,
                 "categorizer_state_doc_count":%d,"filter_ids":%s%s,
                 "entries":{"model_state":[%s],"categorizer_state":[%s]}}]}
                """, esBuildHash, arch, os, SOURCE_JOB, SNAPSHOT, modelDocs, categorization ? 1 : 0, filterIds, feed, model, cat)
                .getBytes(StandardCharsets.UTF_8)
        );
        entries.put(
            base + "job.json",
            String.format(Locale.ROOT, """
                {"job_id":"%s","description":"a copy of %s","analysis_config":{"bucket_span":"15m","detectors":[{"function":"count"}]%s},
                 "data_description":{"time_field":"timestamp"},"custom_settings":{"owner":"me"}}
                """, SOURCE_JOB, SOURCE_JOB, categorization ? ",\"categorization_field_name\":\"message\"" : "")
                .getBytes(StandardCharsets.UTF_8)
        );
        if (datafeed) {
            entries.put(
                base + "datafeed.json",
                ("{\"datafeed_id\":\"datafeed-"
                    + SOURCE_JOB
                    + "\",\"job_id\":\""
                    + SOURCE_JOB
                    + "\",\"indices\":[\"cluster-A:logs-*\"],\"query_delay\":\"90s\"}").getBytes(StandardCharsets.UTF_8)
            );
        }
        for (String filter : filters) {
            entries.put(
                base + "filters/" + filter + ".json",
                ("{\"filter_id\":\"" + filter + "\",\"items\":[\"a.com\",\"b.com\"]}").getBytes(StandardCharsets.UTF_8)
            );
        }
        entries.put(base + "snapshot.json", String.format(Locale.ROOT, """
            {"job_id":"%s","snapshot_id":"%s","snapshot_doc_count":%d,"model_size_stats":{"job_id":"%s","model_bytes":1000},
             "quantiles":{"job_id":"%s","timestamp":1,"quantile_state":"q"}}
            """, SOURCE_JOB, SNAPSHOT, modelDocs, SOURCE_JOB, SOURCE_JOB).getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i <= modelDocs; i++) {
            entries.put(base + "state/model/" + i + ".json", ("{\"compressed\":[\"m" + i + "\"]}").getBytes(StandardCharsets.UTF_8));
        }
        if (categorization) {
            entries.put(base + "state/categorizer/1.json", "{\"categorization_status\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        }
        withChecksums();
    }

    /** A bundle of a job with no snapshot: configuration only (decision Q34). */
    static TestBundle configOnly(boolean datafeed) {
        return new TestBundle(datafeed);
    }

    private TestBundle(boolean datafeed) {
        this.categorization = false;
        this.datafeed = datafeed;
        String base = "jobs/" + SOURCE_JOB + "/";
        String feed = datafeed ? ",\"datafeed\":{\"datafeed_id\":\"datafeed-" + SOURCE_JOB + "\",\"remote_clusters\":[]}" : "";
        entries.put(
            "manifest.json",
            String.format(
                Locale.ROOT,
                """
                    {"format_version":1,"export_time":"2026-02-02T05:55:00Z",
                     "source":{"cluster_uuid":"uuid-1","es_version":"9.7.0","es_build_hash":"hash-1","ml_cpp_build":"ml-1","architecture":"x86_64","os":"linux"},
                     "jobs":[{"job_id":"%s","job_state":"closed","snapshot_id":null,"learned_state":false,"snapshot_doc_count":0,
                     "categorizer_state_doc_count":0,"filter_ids":[]%s,"entries":{"model_state":[],"categorizer_state":[]}}]}
                    """,
                SOURCE_JOB,
                feed
            ).getBytes(StandardCharsets.UTF_8)
        );
        entries.put(base + "job.json", String.format(Locale.ROOT, """
            {"job_id":"%s","analysis_config":{"bucket_span":"15m","detectors":[{"function":"count"}]},
             "data_description":{"time_field":"timestamp"}}
            """, SOURCE_JOB).getBytes(StandardCharsets.UTF_8));
        if (datafeed) {
            entries.put(
                base + "datafeed.json",
                ("{\"datafeed_id\":\"datafeed-" + SOURCE_JOB + "\",\"job_id\":\"" + SOURCE_JOB + "\",\"indices\":[\"logs-*\"]}").getBytes(
                    StandardCharsets.UTF_8
                )
            );
        }
        withChecksums();
    }

    /** Adds {@code chunks} category definition entries of {@code perChunk} definitions each, and lists them in the manifest. */
    TestBundle withCategoryChunks(int chunks, int perChunk) {
        String manifest = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
        entries.put(
            "manifest.json",
            manifest.replace(
                "\"filter_ids\"",
                "\"categories\":{\"count\":" + chunks * perChunk + ",\"chunks\":" + chunks + "},\"filter_ids\""
            ).getBytes(StandardCharsets.UTF_8)
        );
        String base = "jobs/" + SOURCE_JOB + "/";
        int id = 1;
        for (int c = 1; c <= chunks; c++) {
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < perChunk; i++, id++) {
                lines.append(
                    "{\"job_id\":\""
                        + SOURCE_JOB
                        + "\",\"category_id\":"
                        + id
                        + ",\"terms\":\"t"
                        + id
                        + "\",\"result_type\":\"category_definition\"}\n"
                );
            }
            entries.put(base + "categories/" + c + ".json", lines.toString().getBytes(StandardCharsets.UTF_8));
        }
        return withChecksums();
    }

    /** Lists the calendars of the source job in the manifest. */
    TestBundle withCalendars(String idsJson) {
        String manifest = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
        entries.put(
            "manifest.json",
            manifest.replace("\"filter_ids\"", "\"calendar_ids\":" + idsJson + ",\"filter_ids\"").getBytes(StandardCharsets.UTF_8)
        );
        return withChecksums();
    }

    /** Writes {@code checksums.json} for the current entries, as the last entry. */
    TestBundle withChecksums() {
        entries.remove("checksums.json");
        StringBuilder sums = new StringBuilder();
        for (var e : entries.entrySet()) {
            sums.append(sums.isEmpty() ? "" : ",").append("\"" + e.getKey() + "\":\"" + BundleReader.sha256(e.getValue()) + "\"");
        }
        entries.put("checksums.json", ("{\"algorithm\":\"SHA-256\",\"checksums\":{" + sums + "}}").getBytes(StandardCharsets.UTF_8));
        return this;
    }

    String name(String relative) {
        return "jobs/" + SOURCE_JOB + "/" + relative;
    }

    byte[] zip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(PREFIX + e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
