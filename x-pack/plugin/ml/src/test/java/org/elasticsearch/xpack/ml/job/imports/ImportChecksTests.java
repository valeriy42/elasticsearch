/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.core.ml.MlConfigVersion;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

public class ImportChecksTests extends ESTestCase {

    private static JobExportManifest.Source source(String hash, String ml, String arch, String os) {
        return new JobExportManifest.Source("uuid", "9.7.0", hash, ml, arch, os);
    }

    private static JobExportManifest.Source atVersion(String esVersion) {
        return new JobExportManifest.Source("uuid", esVersion, "h", "m", "a", "o");
    }

    private static ImportManifest.JobEntry jobWithMinVersion(String minVersion) {
        return new ImportManifest.JobEntry("job", "s1", minVersion, 1, 0, null, List.of(), null, List.of(), List.of(), List.of());
    }

    public void testSameMajorAndMinorPassesWhateverThePatchAndTheBuild() {
        ImportChecks.esVersionDiffers(atVersion("9.7.0"), atVersion("9.7.3"));
        ImportChecks.esVersionDiffers(atVersion("9.7.3"), atVersion("9.7.0-SNAPSHOT"));
        ImportChecks.esVersionDiffers(source("h1", "m1", "a", "o"), source("h2", "m2", "a", "o"));
    }

    public void testDifferentMajorOrMinorIsRejected() {
        for (String other : List.of("9.6.9", "9.8.0", "8.7.0", "10.7.0")) {
            ImportFailure e = expectThrows(ImportFailure.class, () -> ImportChecks.esVersionDiffers(atVersion("9.7.0"), atVersion(other)));
            assertThat(e.check(), equalTo("es_version_differs"));
            assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
        }
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportChecks.esVersionDiffers(atVersion("nine"), atVersion("9.7.0"))).check(),
            equalTo("es_version_differs")
        );
    }

    public void testSnapshotMinVersionAboveTheTargetIsRejected() {
        ImportChecks.snapshotMinVersionAboveTarget(jobWithMinVersion("9.0.0"), MlConfigVersion.CURRENT);
        ImportChecks.snapshotMinVersionAboveTarget(jobWithMinVersion(MlConfigVersion.CURRENT.toString()), MlConfigVersion.CURRENT);
        ImportFailure e = expectThrows(
            ImportFailure.class,
            () -> ImportChecks.snapshotMinVersionAboveTarget(jobWithMinVersion("9.0.0"), MlConfigVersion.V_8_9_0)
        );
        assertThat(e.check(), equalTo("snapshot_min_version_above_target"));
        assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(
            expectThrows(
                ImportFailure.class,
                () -> ImportChecks.snapshotMinVersionAboveTarget(jobWithMinVersion("x"), MlConfigVersion.CURRENT)
            ).check(),
            equalTo("manifest")
        );
    }

    public void testSnapshotBelowTheFloorIsRejectedWithTheUpgradeHint() {
        ImportChecks.snapshotTooOld(jobWithMinVersion("8.3.0"));
        ImportChecks.snapshotTooOld(jobWithMinVersion("9.0.0"));
        for (String old : List.of("8.2.0", "7.17.0", "6.3.0")) {
            ImportFailure e = expectThrows(ImportFailure.class, () -> ImportChecks.snapshotTooOld(jobWithMinVersion(old)));
            assertThat(e.check(), equalTo("snapshot_too_old"));
            assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
            assertThat(e.getMessage(), containsString("newer model snapshot"));
        }
    }

    public void testArchitectureNamesAreNormalizedBeforeTheyAreCompared() {
        assertThat(ImportChecks.platformWarnings(source("h", "m", "amd64", "linux"), source("h", "m", "x86_64", "linux")), empty());
        assertThat(ImportChecks.platformWarnings(source("h", "m", "aarch64", "linux"), source("h", "m", "arm64", "linux")), empty());
        List<Warning> warnings = ImportChecks.platformWarnings(source("h", "m", "aarch64", "macos"), source("h", "m", "amd64", "linux"));
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).check(), equalTo("platform_differs"));
    }

    public void testChecksumsMustCoverEveryEntryAndMatch() {
        Map<String, String> read = new LinkedHashMap<>();
        read.put("manifest.json", BundleReader.sha256("a".getBytes(StandardCharsets.UTF_8)));
        String ok = "{\"algorithm\":\"SHA-256\",\"checksums\":{\"manifest.json\":\"" + read.get("manifest.json") + "\"}}";
        ImportChecks.checksums(ok.getBytes(StandardCharsets.UTF_8), read);

        String wrong = ok.replace(read.get("manifest.json"), "00");
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportChecks.checksums(wrong.getBytes(StandardCharsets.UTF_8), read)).check(),
            equalTo("checksums_match")
        );

        String extra = ok.replace("}}", "},\"other.json\":\"00\"}}").replace("}},\"other", "},\"other");
        assertThat(
            expectThrows(
                ImportFailure.class,
                () -> ImportChecks.checksums("{\"algorithm\":\"SHA-256\",\"checksums\":{}}".getBytes(StandardCharsets.UTF_8), read)
            ).check(),
            equalTo("checksums_cover_entries")
        );
        assertThat(
            expectThrows(
                ImportFailure.class,
                () -> ImportChecks.checksums("{\"algorithm\":\"MD5\",\"checksums\":{}}".getBytes(StandardCharsets.UTF_8), read)
            ).check(),
            equalTo("checksums_match")
        );
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportChecks.checksums("not json".getBytes(StandardCharsets.UTF_8), read)).check(),
            equalTo("checksums_match")
        );
    }

    public void testModelSizeWarningOnlyAboveTheLimit() {
        assertThat(ImportChecks.modelSizeWarnings(100, 100), empty());
        assertThat(ImportChecks.modelSizeWarnings(101, 100).get(0).check(), equalTo("model_bytes_above_limit"));
    }

    public void testFreeTextWarningNeedsARenameAndAHit() {
        Map<String, Object> job = Map.of("description", "copy of src", "custom_settings", Map.of("a", "b"));
        assertThat(ImportChecks.freeTextWarnings(job, "src", "src"), empty());
        assertThat(ImportChecks.freeTextWarnings(job, "other", "copy"), empty());
        List<Warning> warnings = ImportChecks.freeTextWarnings(job, "src", "copy");
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).message().contains("description"), equalTo(true));
        assertThat(warnings.get(0).message().contains("custom_settings"), equalTo(false));
    }

    public void testRemoteAliasWarningNamesOnlyTheAliasesWithoutConnection() {
        List<Warning> warnings = ImportChecks.remoteAliasWarnings(List.of("a", "b"), "a"::equals);
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).message().contains("[b]"), equalTo(true));
        assertThat(ImportChecks.remoteAliasWarnings(List.of("a"), "a"::equals), empty());
    }
}
