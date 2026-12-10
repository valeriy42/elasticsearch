/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xcontent.json.JsonXContent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What import rewrites when the target job ID differs from the source job ID. State bodies are never rewritten.
 * The list is the E4 result: state document IDs, and the job ID fields of the snapshot document and its quantiles.
 */
final class ImportRewrite {

    private ImportRewrite() {}

    /** The datafeed keeps its ID, unless it was named {@code datafeed-<source job ID>}. Then it follows the job. */
    static String targetDatafeedId(String sourceDatafeedId, String sourceJobId, String targetJobId) {
        return sourceDatafeedId.equals("datafeed-" + sourceJobId) ? "datafeed-" + targetJobId : sourceDatafeedId;
    }

    /** Replaces the job ID prefix of a state document ID. */
    static String stateDocId(String sourceDocId, String sourceJobId, String targetJobId) {
        if (sourceDocId.startsWith(sourceJobId + "_") == false) {
            throw new ImportFailure(
                "state_doc_id",
                RestStatus.BAD_REQUEST,
                "the state document ID [" + sourceDocId + "] does not start with [" + sourceJobId + "_]."
            );
        }
        return targetJobId + sourceDocId.substring(sourceJobId.length());
    }

    /** Sets the {@code job_id} fields of the snapshot, its model size stats and its quantiles. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> snapshot(Map<String, Object> snapshot, String targetJobId) {
        Map<String, Object> out = new HashMap<>(snapshot);
        out.put("job_id", targetJobId);
        for (String nested : new String[] { "model_size_stats", "quantiles" }) {
            if (out.get(nested) instanceof Map<?, ?> m) {
                Map<String, Object> copy = new HashMap<>((Map<String, Object>) m);
                copy.put("job_id", targetJobId);
                out.put(nested, copy);
            }
        }
        return out;
    }

    /** The job config for put job. {@code customSettings} is the complete {@code custom_settings} object, because an update replaces it. */
    static Map<String, Object> jobConfig(Map<String, Object> jobConfig, String targetJobId, Map<String, Object> customSettings) {
        Map<String, Object> out = new HashMap<>(jobConfig);
        out.put("job_id", targetJobId);
        out.put("custom_settings", customSettings);
        return out;
    }

    static Map<String, Object> datafeedConfig(Map<String, Object> datafeed, String targetDatafeedId, String targetJobId) {
        Map<String, Object> out = new HashMap<>(datafeed);
        out.put("datafeed_id", targetDatafeedId);
        out.put("job_id", targetJobId);
        return out;
    }

    /** The source {@code custom_settings} plus the {@code portable_import} marker (PR-07). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> customSettingsWithMarker(@Nullable Object sourceCustomSettings, String status, ImportManifest manifest) {
        Map<String, Object> out = sourceCustomSettings instanceof Map<?, ?> m ? new HashMap<>((Map<String, Object>) m) : new HashMap<>();
        Map<String, Object> marker = new HashMap<>();
        marker.put("status", status);
        marker.put("source_cluster_uuid", manifest.source().clusterUuid());
        marker.put("source_job_id", manifest.job().jobId());
        marker.put("snapshot_id", manifest.job().snapshotId());
        marker.put("export_time", manifest.exportTime().toString());
        marker.put("es_version", manifest.source().esVersion());
        out.put("portable_import", marker);
        return out;
    }

    /** The category definitions of a chunk entry (one {@code _source} per line) with the {@code job_id} of the target. */
    static List<Map<String, Object>> categoryDefinitions(byte[] lines, String entryName, String targetJobId) {
        List<Map<String, Object>> out = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] == '\n') {
                Map<String, Object> definition = new HashMap<>(toMap(Arrays.copyOfRange(lines, from, i), entryName));
                definition.put("job_id", targetJobId);
                out.add(definition);
                from = i + 1;
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Set<String> filterItems(Map<String, Object> filter) {
        return filter.get("items") instanceof List<?> items ? new HashSet<>((List<String>) items) : Set.of();
    }

    static Map<String, Object> toMap(byte[] json, String entryName) {
        try {
            return XContentHelper.convertToMap(new BytesArray(json), false, XContentType.JSON).v2();
        } catch (Exception e) {
            throw new ImportFailure("bundle_readable", RestStatus.BAD_REQUEST, "entry [" + entryName + "] is not a JSON object.", e);
        }
    }

    static BytesReference toJson(Map<String, Object> map) throws IOException {
        try (XContentBuilder builder = JsonXContent.contentBuilder()) {
            return BytesReference.bytes(builder.map(map));
        }
    }
}
