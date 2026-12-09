/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.ResourceNotFoundException;
import org.elasticsearch.test.ESTestCase;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

public class JobExportSelectionTests extends ESTestCase {

    public void testDefaultIsCurrentSnapshot() {
        var job = ExportTestFixtures.job("j", "s2", randomBoolean());
        assertThat(JobExportSelection.snapshotIdToExport(job, null), equalTo("s2"));
    }

    public void testNoCurrentSnapshotIsNotFound() {
        var job = ExportTestFixtures.job("j", null, randomBoolean());
        var e = expectThrows(ResourceNotFoundException.class, () -> JobExportSelection.snapshotIdToExport(job, null));
        assertThat(e.getMessage(), containsString("no model snapshot"));
    }

    public void testNamedOlderSnapshotIsAllowedWithoutCategorization() {
        var job = ExportTestFixtures.job("j", "s2", false);
        assertThat(JobExportSelection.snapshotIdToExport(job, "s1"), equalTo("s1"));
    }

    public void testNamedOlderSnapshotIsRejectedWithCategorization() {
        var job = ExportTestFixtures.job("j", "s2", true);
        var e = expectThrows(IllegalArgumentException.class, () -> JobExportSelection.snapshotIdToExport(job, "s1"));
        assertThat(e.getMessage(), containsString("current snapshot [s2]"));
    }

    public void testNamedCurrentSnapshotIsAllowedWithCategorization() {
        var job = ExportTestFixtures.job("j", "s2", true);
        assertThat(JobExportSelection.snapshotIdToExport(job, "s2"), equalTo("s2"));
    }

    public void testNamedSnapshotOnCategorizationJobWithoutCurrentSnapshotIsRejected() {
        var job = ExportTestFixtures.job("j", null, true);
        expectThrows(IllegalArgumentException.class, () -> JobExportSelection.snapshotIdToExport(job, "s1"));
    }
}
