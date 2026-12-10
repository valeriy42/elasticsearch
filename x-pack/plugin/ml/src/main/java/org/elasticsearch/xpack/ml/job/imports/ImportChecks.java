/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.MachineLearningField;
import org.elasticsearch.xpack.core.ml.MlConfigVersion;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The named checks of the import contract that need no write. Each failure carries the check name. */
final class ImportChecks {

    private ImportChecks() {}

    private static final Pattern MAJOR_MINOR = Pattern.compile("^(\\d+)\\.(\\d+)\\.");

    /** Check 2 (decisions Q26 to Q28). Source and target run the same major and minor version. Any patch and any build pass. */
    static void esVersionDiffers(JobExportManifest.Source bundle, JobExportManifest.Source local) {
        String exported = majorMinor(bundle.esVersion());
        if (exported.equals(majorMinor(local.esVersion())) == false) {
            throw new ImportFailure(
                "es_version_differs",
                RestStatus.BAD_REQUEST,
                "the bundle was exported by Elasticsearch ["
                    + bundle.esVersion()
                    + "]. This node runs ["
                    + local.esVersion()
                    + "]. Import needs the same major and minor version. Upgrade the source or the target to the same minor first."
            );
        }
    }

    private static String majorMinor(String version) {
        Matcher matcher = MAJOR_MINOR.matcher(version);
        if (matcher.find() == false) {
            throw new ImportFailure(
                "es_version_differs",
                RestStatus.BAD_REQUEST,
                "[" + version + "] is not an Elasticsearch release version."
            );
        }
        return matcher.group(1) + "." + matcher.group(2);
    }

    private static MlConfigVersion minVersion(ImportManifest.JobEntry job) {
        try {
            return MlConfigVersion.fromString(job.minVersion());
        } catch (IllegalArgumentException e) {
            throw new ImportFailure("manifest", RestStatus.BAD_REQUEST, "min_version [" + job.minVersion() + "] is not a version.", e);
        }
    }

    /** Check 2 (decision Q28). A native open on a node below the snapshot {@code min_version} is refused, so the import is too. */
    static void snapshotMinVersionAboveTarget(ImportManifest.JobEntry job, MlConfigVersion target) {
        if (minVersion(job).after(target)) {
            throw new ImportFailure(
                "snapshot_min_version_above_target",
                RestStatus.BAD_REQUEST,
                "snapshot [" + job.snapshotId() + "] needs ML config version [" + job.minVersion() + "]. This node has [" + target + "]."
            );
        }
    }

    /** Check 3 (decision Q28). The same floor as the native open ({@code TransportOpenJobAction}), with the way out. */
    static void snapshotTooOld(ImportManifest.JobEntry job) {
        if (minVersion(job).before(MachineLearningField.MIN_SUPPORTED_SNAPSHOT_VERSION)) {
            throw new ImportFailure(
                "snapshot_too_old",
                RestStatus.BAD_REQUEST,
                "snapshot ["
                    + job.snapshotId()
                    + "] has min_version ["
                    + job.minVersion()
                    + "], below ["
                    + MachineLearningField.MIN_SUPPORTED_SNAPSHOT_VERSION
                    + "]. Revert the source job to a newer model snapshot or reset it, then export again."
            );
        }
    }

    /** Check 3, the part that needs only the manifest. */
    static void entryCounts(ImportManifest.JobEntry job) {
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
        if (usesCategorization && job.categorizerState().isEmpty()) {
            throw new ImportFailure(
                "categorizer_state_required",
                RestStatus.BAD_REQUEST,
                "the job uses categorization and the bundle has no categorizer state."
            );
        }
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
