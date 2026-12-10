/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The parsed {@code manifest.json} of a bundle. The format is written by {@link JobExportManifest}. */
public record ImportManifest(Instant exportTime, JobExportManifest.Source source, JobEntry job) {

    public record StateEntry(String entry, String docId) {}

    public record JobEntry(
        String jobId,
        @Nullable String snapshotId,
        int snapshotDocCount,
        int categorizerStateDocCount,
        @Nullable String latestRecordTimeStamp,
        List<String> filterIds,
        @Nullable String datafeedId,
        List<String> remoteClusters,
        List<StateEntry> modelState,
        List<StateEntry> categorizerState,
        int categoryChunks,
        List<String> calendarIds
    ) {}

    /** Checks 1 of the import contract: the format version is supported, the manifest is well formed and holds exactly 1 job. */
    public static ImportManifest parse(byte[] bytes) {
        Map<String, Object> root;
        try {
            root = XContentHelper.convertToMap(new BytesArray(bytes), false, XContentType.JSON).v2();
        } catch (Exception e) {
            throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "manifest.json is not valid JSON.", e);
        }
        if (Integer.valueOf(JobExportManifest.FORMAT_VERSION).equals(root.get("format_version")) == false) {
            throw new ImportFailure(
                "format_version",
                RestStatus.BAD_REQUEST,
                "format_version is [" + root.get("format_version") + "]. This node reads version " + JobExportManifest.FORMAT_VERSION + "."
            );
        }
        try {
            Map<String, Object> source = map(root.get("source"), "source");
            List<?> jobs = (List<?>) root.get("jobs");
            if (jobs == null || jobs.size() != 1) {
                throw new ImportFailure(
                    "manifest",
                    RestStatus.BAD_REQUEST,
                    "the bundle must hold exactly 1 job. It holds " + (jobs == null ? 0 : jobs.size()) + "."
                );
            }
            Map<String, Object> job = map(jobs.get(0), "jobs[0]");
            Map<String, Object> entries = map(job.get("entries"), "entries");
            Map<String, Object> datafeed = job.get("datafeed") == null ? null : map(job.get("datafeed"), "datafeed");
            return new ImportManifest(
                Instant.parse(string(root, "export_time")),
                new JobExportManifest.Source(
                    string(source, "cluster_uuid"),
                    string(source, "es_version"),
                    (String) source.get("es_build_hash"),
                    string(source, "ml_cpp_build"),
                    string(source, "architecture"),
                    string(source, "os")
                ),
                new JobEntry(
                    string(job, "job_id"),
                    (String) job.get("snapshot_id"),
                    integer(job, "snapshot_doc_count"),
                    integer(job, "categorizer_state_doc_count"),
                    (String) job.get("latest_record_time_stamp"),
                    strings(job.get("filter_ids")),
                    datafeed == null ? null : string(datafeed, "datafeed_id"),
                    datafeed == null ? List.of() : strings(datafeed.get("remote_clusters")),
                    stateEntries(entries.get("model_state")),
                    stateEntries(entries.get("categorizer_state")),
                    job.get("categories") == null ? 0 : integer(map(job.get("categories"), "categories"), "chunks"),
                    strings(job.get("calendar_ids"))
                )
            );
        } catch (ClassCastException | NullPointerException | DateTimeParseException e) {
            throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "manifest.json is not well formed. " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value, String name) {
        if (value instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "manifest.json field [" + name + "] must be an object.");
    }

    private static String string(Map<String, Object> map, String name) {
        if (map.get(name) instanceof String s) {
            return s;
        }
        throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "manifest.json field [" + name + "] must be a string.");
    }

    private static int integer(Map<String, Object> map, String name) {
        if (map.get(name) instanceof Integer i) {
            return i;
        }
        throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "manifest.json field [" + name + "] must be an integer.");
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value != null) {
            for (Object o : (List<?>) value) {
                out.add((String) o);
            }
        }
        return out;
    }

    private static List<StateEntry> stateEntries(Object value) {
        List<StateEntry> out = new ArrayList<>();
        for (Object o : (List<?>) value) {
            Map<String, Object> m = map(o, "state entry");
            out.add(new StateEntry(string(m, "entry"), string(m, "doc_id")));
        }
        return out;
    }

    /** Entry names in bundle order, as the export writes them. */
    public List<String> entryNames() {
        String base = JobExportManifest.jobEntry(job.jobId(), "");
        List<String> names = new ArrayList<>();
        names.add(base + "job.json");
        if (job.datafeedId() != null) {
            names.add(base + "datafeed.json");
        }
        job.filterIds().forEach(id -> names.add(base + JobExportManifest.filterEntry(id)));
        if (job.snapshotId() != null) {
            names.add(base + "snapshot.json");
        }
        job.modelState().forEach(e -> names.add(base + e.entry()));
        job.categorizerState().forEach(e -> names.add(base + e.entry()));
        for (int i = 1; i <= job.categoryChunks(); i++) {
            names.add(base + JobExportManifest.categoryEntry(i));
        }
        return names;
    }
}
