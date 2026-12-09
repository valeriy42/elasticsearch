/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.xpack.core.ml.job.config.AnalysisConfig;
import org.elasticsearch.xpack.core.ml.job.config.DataDescription;
import org.elasticsearch.xpack.core.ml.job.config.Detector;
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;

import java.util.Date;
import java.util.List;

final class ExportTestFixtures {

    private ExportTestFixtures() {}

    static Job job(String jobId, String currentSnapshotId, boolean categorization) {
        Detector.Builder detector = new Detector.Builder("count", null);
        if (categorization) {
            detector.setByFieldName("mlcategory");
        }
        AnalysisConfig.Builder analysis = new AnalysisConfig.Builder(List.of(detector.build()));
        if (categorization) {
            analysis.setCategorizationFieldName("message");
        }
        return new Job.Builder(jobId).setCreateTime(new Date())
            .setAnalysisConfig(analysis)
            .setDataDescription(new DataDescription.Builder())
            .setModelSnapshotId(currentSnapshotId)
            .build();
    }

    static ModelSnapshot snapshot(String jobId, String snapshotId, int docCount) {
        return new ModelSnapshot.Builder(jobId).setSnapshotId(snapshotId)
            .setSnapshotDocCount(docCount)
            .setTimestamp(new Date(1_700_000_000_000L))
            .setLatestRecordTimeStamp(new Date(1_700_000_100_000L))
            .build();
    }
}
