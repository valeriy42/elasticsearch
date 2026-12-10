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
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/** The named checks of the import contract that need no write. Each failure carries the check name. */
final class ImportChecks {

    private ImportChecks() {}

    /** Check 2. A bundle is imported only into a node of the same Elasticsearch build and the same ML native build. */
    static void sameBuild(JobExportManifest.Source bundle, JobExportManifest.Source local) {
        if (bundle.esBuildHash() == null || bundle.esBuildHash().equals(local.esBuildHash()) == false) {
            throw new ImportFailure(
                "same_build",
                RestStatus.BAD_REQUEST,
                "the bundle was exported by Elasticsearch build ["
                    + bundle.esBuildHash()
                    + "]. This node runs build ["
                    + local.esBuildHash()
                    + "]."
            );
        }
        if (bundle.mlCppBuild().equals(local.mlCppBuild()) == false) {
            throw new ImportFailure(
                "same_build",
                RestStatus.BAD_REQUEST,
                "the bundle was exported with ML native build ["
                    + bundle.mlCppBuild()
                    + "]. This node runs build ["
                    + local.mlCppBuild()
                    + "]."
            );
        }
    }

    /** Check 3, the part that needs only the manifest. */
    static void entryCounts(ImportManifest.JobEntry job) {
        if (job.snapshotId() == null) {
            if (job.modelState().isEmpty() == false || job.categorizerState().isEmpty() == false || job.categoryChunks() != 0) {
                throw new ImportFailure(
                    "entry_counts",
                    RestStatus.BAD_REQUEST,
                    "a job with no snapshot must have no state or category entries."
                );
            }
            return;
        }
        if (job.modelState().isEmpty() || job.modelState().size() != job.snapshotDocCount()) {
            throw new ImportFailure(
                "entry_counts",
                RestStatus.BAD_REQUEST,
                "the manifest lists "
                    + job.modelState().size()
                    + " model state entries. snapshot_doc_count is "
                    + job.snapshotDocCount()
                    + "."
            );
        }
        if (job.categorizerState().size() != job.categorizerStateDocCount()) {
            throw new ImportFailure(
                "entry_counts",
                RestStatus.BAD_REQUEST,
                "the manifest lists "
                    + job.categorizerState().size()
                    + " categorizer state entries. categorizer_state_doc_count is "
                    + job.categorizerStateDocCount()
                    + "."
            );
        }
    }

    /** Check 3, the part that needs the job config. */
    static void categorizerStateRequired(boolean usesCategorization, ImportManifest.JobEntry job) {
        if (usesCategorization && job.snapshotId() != null && job.categorizerState().isEmpty()) {
            throw new ImportFailure(
                "categorizer_state_required",
                RestStatus.BAD_REQUEST,
                "the job uses categorization and the bundle has no categorizer state."
            );
        }
    }

    /** The filter of the bundle has other items than the filter of the same ID on the target. The target filter is kept. */
    @Nullable
    static Warning filterContentDiffers(String filterId, Set<String> bundleItems, Set<String> targetItems) {
        if (bundleItems.equals(targetItems)) {
            return null;
        }
        Set<String> onlyBundle = new TreeSet<>(bundleItems);
        onlyBundle.removeAll(targetItems);
        Set<String> onlyTarget = new TreeSet<>(targetItems);
        onlyTarget.removeAll(bundleItems);
        return new Warning(
            "filter_content_differs",
            "the filter ["
                + filterId
                + "] exists on this cluster with other items. It was not changed. The bundle has "
                + onlyBundle.size()
                + " items that it lacks and it has "
                + onlyTarget.size()
                + " items that the bundle lacks. The job uses the filter of this cluster."
        );
    }

    static Warning noLearnedState() {
        return new Warning("no_learned_state", "the source job had no model snapshot. The imported job starts with no learned state.");
    }

    static Warning calendarsNotMoved(List<String> calendarIds) {
        return new Warning(
            "calendars_not_moved",
            "the calendars "
                + calendarIds
                + " applied to the source job. Calendars are not in the bundle. Create them on this cluster and add the job."
        );
    }

    /** Verifies {@code checksums.json} against the SHA-256 of every entry read before it. */
    static void checksums(byte[] checksumsJson, Map<String, String> readEntries) {
        Map<String, Object> root;
        try {
            root = XContentHelper.convertToMap(new BytesArray(checksumsJson), false, XContentType.JSON).v2();
        } catch (Exception e) {
            throw new ImportFailure("checksums_match", RestStatus.BAD_REQUEST, "checksums.json is not valid JSON.", e);
        }
        if ("SHA-256".equals(root.get("algorithm")) == false || root.get("checksums") instanceof Map<?, ?> == false) {
            throw new ImportFailure("checksums_match", RestStatus.BAD_REQUEST, "checksums.json must use the algorithm SHA-256.");
        }
        Map<?, ?> expected = (Map<?, ?>) root.get("checksums");
        if (expected.keySet().equals(readEntries.keySet()) == false) {
            TreeSet<Object> unlisted = new TreeSet<>(readEntries.keySet());
            unlisted.removeAll(expected.keySet());
            TreeSet<Object> unread = new TreeSet<>(expected.keySet());
            unread.removeAll(readEntries.keySet());
            throw new ImportFailure(
                "checksums_cover_entries",
                RestStatus.BAD_REQUEST,
                "entries without a checksum: " + unlisted + ". Checksums without an entry: " + unread + "."
            );
        }
        for (Map.Entry<String, String> read : readEntries.entrySet()) {
            if (read.getValue().equals(expected.get(read.getKey())) == false) {
                throw new ImportFailure(
                    "checksums_match",
                    RestStatus.BAD_REQUEST,
                    "the SHA-256 of entry [" + read.getKey() + "] differs from checksums.json."
                );
            }
        }
    }

    static String normalizedArchitecture(String architecture) {
        return switch (architecture) {
            case "amd64", "x86_64" -> "x86_64";
            case "arm64", "aarch64" -> "aarch64";
            default -> architecture;
        };
    }

    /** Check 7 and the remote alias warning. Free text and model size warnings need the job and are built in the importer. */
    static List<Warning> platformWarnings(JobExportManifest.Source bundle, JobExportManifest.Source local) {
        List<Warning> warnings = new ArrayList<>();
        if (normalizedArchitecture(bundle.architecture()).equals(normalizedArchitecture(local.architecture())) == false
            || bundle.os().equals(local.os()) == false) {
            warnings.add(
                new Warning(
                    "platform_differs",
                    "The bundle comes from "
                        + bundle.architecture()
                        + " "
                        + bundle.os()
                        + ". This node is "
                        + local.architecture()
                        + " "
                        + local.os()
                        + ". Scores can differ in a small share of buckets."
                )
            );
        }
        return warnings;
    }

    static List<Warning> remoteAliasWarnings(List<String> remoteClusters, Predicate<String> registered) {
        List<String> missing = remoteClusters.stream().filter(alias -> registered.test(alias) == false).toList();
        if (missing.isEmpty()) {
            return List.of();
        }
        return List.of(
            new Warning(
                "remote_cluster_not_connected",
                "The datafeed reads from the remote clusters "
                    + missing
                    + ". This cluster has no connection to them. Set up the connections before you start the datafeed."
            )
        );
    }

    /** Check 8. The model size is a warning, because on Linux it is the process memory and not the state size. */
    static List<Warning> modelSizeWarnings(long modelBytes, long modelMemoryLimitBytes) {
        if (modelBytes <= modelMemoryLimitBytes) {
            return List.of();
        }
        return List.of(
            new Warning(
                "model_bytes_above_limit",
                "The snapshot reports model_bytes "
                    + modelBytes
                    + ". The job has model_memory_limit "
                    + modelMemoryLimitBytes
                    + " bytes. The job can hit the limit when it runs."
            )
        );
    }

    static List<Warning> freeTextWarnings(Map<String, Object> jobConfig, String sourceJobId, String targetJobId) {
        if (sourceJobId.equals(targetJobId)) {
            return List.of();
        }
        List<String> fields = new ArrayList<>();
        for (String field : List.of("description", "custom_settings")) {
            Object value = jobConfig.get(field);
            if (value != null && value.toString().contains(sourceJobId)) {
                fields.add(field);
            }
        }
        if (fields.isEmpty()) {
            return List.of();
        }
        return List.of(
            new Warning(
                "job_id_in_free_text",
                "The source job ID [" + sourceJobId + "] appears in " + fields + ". Import copies these fields unchanged."
            )
        );
    }
}
