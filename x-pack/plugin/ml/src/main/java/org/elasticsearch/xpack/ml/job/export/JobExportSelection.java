/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.core.Nullable;
import org.elasticsearch.xpack.core.ml.job.config.Job;

import java.util.Locale;

/**
 * Chooses the snapshot to export. A job with categorization has one categorizer state document that holds the state of the last
 * persist, so only its current snapshot is consistent.
 */
public final class JobExportSelection {

    private JobExportSelection() {}

    /**
     * @return the snapshot ID, or null if no snapshot is requested and the job has none (configuration only, decision Q34)
     * @throws IllegalArgumentException if a categorization job is asked for a snapshot that is not its current one
     */
    @Nullable
    public static String snapshotIdToExport(Job job, @Nullable String requestedSnapshotId) {
        String currentSnapshotId = job.getModelSnapshotId();
        if (requestedSnapshotId == null) {
            return currentSnapshotId;
        }
        boolean hasCategorization = job.getAnalysisConfig().getCategorizationFieldName() != null;
        if (hasCategorization && requestedSnapshotId.equals(currentSnapshotId) == false) {
            throw new IllegalArgumentException(
                String.format(
                    Locale.ROOT,
                    "Job [%s] uses categorization. Only its current snapshot [%s] can be exported. Omit snapshot_id to export it.",
                    job.getId(),
                    currentSnapshotId
                )
            );
        }
        return requestedSnapshotId;
    }
}
