/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.apache.lucene.util.Constants;
import org.elasticsearch.Build;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.transport.RemoteClusterAware;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.json.JsonXContent;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.config.JobState;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;
import org.elasticsearch.xpack.ml.process.MlControllerHolder;

import java.io.IOException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.TimeoutException;

/** Builds {@code manifest.json}. It holds only values known before the first state document is read. */
public final class JobExportManifest {

    public static final int FORMAT_VERSION = 1;
    public static final String MANIFEST_ENTRY = "manifest.json";
    public static final String CHECKSUMS_ENTRY = "checksums.json";

    /** Where the bundle was made. The architecture and OS describe the node that ran the export. */
    public record Source(String clusterUuid, String esVersion, String esBuildHash, String mlCppBuild, String architecture, String os) {

        /** The values of this node. Import compares them with the values of the bundle. */
        public static Source local(String clusterUuid, MlControllerHolder mlControllerHolder) {
            return new Source(
                clusterUuid,
                Build.current().version(),
                Build.current().hash(),
                mlCppBuild(mlControllerHolder),
                Constants.OS_ARCH,
                Constants.LINUX ? "linux" : Constants.MAC_OS_X ? "macos" : Constants.WINDOWS ? "windows" : Constants.OS_NAME
            );
        }

        private static String mlCppBuild(MlControllerHolder holder) {
            try {
                Object hash = holder.getMlController().getNativeCodeInfo().get("build_hash");
                return hash == null ? "unknown" : hash.toString();
            } catch (TimeoutException e) {
                return "unknown";
            }
        }
    }

    private JobExportManifest() {}

    /** Zip entry path of a job-level file, for example {@code jobs/my-job/job.json}. */
    public static String jobEntry(String jobId, String relativePath) {
        return "jobs/" + jobId + "/" + relativePath;
    }

    /** Path of a state entry relative to {@code jobs/<job_id>/}. The number is 1-based and equals the document suffix. */
    public static String modelStateEntry(int docNum) {
        return "state/model/" + docNum + ".json";
    }

    public static String categorizerStateEntry(int docNum) {
        return "state/categorizer/" + docNum + ".json";
    }

    /** Path of a filter entry relative to {@code jobs/<job_id>/}. */
    public static String filterEntry(String filterId) {
        return "filters/" + filterId + ".json";
    }

    /** Path of a category definition chunk relative to {@code jobs/<job_id>/}. The number is 1-based. */
    public static String categoryEntry(int chunkNum) {
        return "categories/" + chunkNum + ".json";
    }

    public static BytesReference build(
        Instant exportTime,
        Source source,
        Job job,
        JobState jobState,
        @Nullable ModelSnapshot snapshot,
        @Nullable DatafeedConfig datafeed,
        List<String> modelStateDocIds,
        List<String> categorizerStateDocIds,
        int categoryDefinitionCount,
        int categoryChunks,
        List<String> calendarIds
    ) throws IOException {
        try (XContentBuilder builder = JsonXContent.contentBuilder()) {
            builder.startObject();
            builder.field("format_version", FORMAT_VERSION);
            builder.field("export_time", exportTime.toString());
            builder.startObject("source")
                .field("cluster_uuid", source.clusterUuid())
                .field("es_version", source.esVersion())
                .field("es_build_hash", source.esBuildHash())
                .field("ml_cpp_build", source.mlCppBuild())
                .field("architecture", source.architecture())
                .field("os", source.os())
                .endObject();
            builder.startArray("jobs");
            builder.startObject();
            builder.field("job_id", job.getId());
            builder.field("job_state", jobState.toString());
            builder.field("snapshot_id", snapshot == null ? null : snapshot.getSnapshotId());
            builder.field("learned_state", snapshot != null);
            if (snapshot != null) {
                builder.field("snapshot_timestamp", toIso(snapshot.getTimestamp()));
                if (snapshot.getLatestRecordTimeStamp() != null) {
                    builder.field("latest_record_time_stamp", toIso(snapshot.getLatestRecordTimeStamp()));
                }
                builder.field("min_version", snapshot.getMinVersion().toString());
            }
            builder.field("snapshot_doc_count", modelStateDocIds.size());
            builder.field("categorizer_state_doc_count", categorizerStateDocIds.size());
            builder.field("filter_ids", new TreeSet<>(job.getAnalysisConfig().extractReferencedFilters()));
            builder.startObject("categories").field("count", categoryDefinitionCount).field("chunks", categoryChunks).endObject();
            builder.field("calendar_ids", calendarIds);
            if (datafeed != null) {
                builder.startObject("datafeed")
                    .field("datafeed_id", datafeed.getId())
                    .field("remote_clusters", remoteClusterAliases(datafeed.getIndices()))
                    .endObject();
            }
            builder.startObject("entries");
            writeEntries(builder, "model_state", modelStateDocIds, true);
            writeEntries(builder, "categorizer_state", categorizerStateDocIds, false);
            builder.endObject();
            builder.endObject();
            builder.endArray();
            builder.endObject();
            return BytesReference.bytes(builder);
        }
    }

    /** Remote cluster aliases found in the indices, sorted. A leading {@code -} on an exclusion is not part of the alias. */
    static List<String> remoteClusterAliases(List<String> indices) {
        TreeSet<String> aliases = new TreeSet<>();
        for (String index : indices) {
            String alias = RemoteClusterAware.splitIndexName(index).clusterAlias();
            if (alias != null) {
                aliases.add(alias.startsWith("-") ? alias.substring(1) : alias);
            }
        }
        return List.copyOf(aliases);
    }

    private static void writeEntries(XContentBuilder builder, String name, List<String> docIds, boolean model) throws IOException {
        builder.startArray(name);
        for (int i = 0; i < docIds.size(); i++) {
            builder.startObject()
                .field("entry", model ? modelStateEntry(i + 1) : categorizerStateEntry(i + 1))
                .field("doc_id", docIds.get(i))
                .endObject();
        }
        builder.endArray();
    }

    private static String toIso(Date date) {
        return Instant.ofEpochMilli(date.getTime()).toString();
    }
}
