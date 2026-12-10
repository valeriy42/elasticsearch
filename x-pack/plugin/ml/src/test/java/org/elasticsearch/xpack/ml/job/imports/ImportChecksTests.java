/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction.Warning;
import org.elasticsearch.xpack.ml.job.export.JobExportManifest;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

public class ImportChecksTests extends ESTestCase {

    private static JobExportManifest.Source source(String hash, String ml, String arch, String os) {
        return new JobExportManifest.Source("uuid", "9.7.0", hash, ml, arch, os);
    }

    public void testSameBuildNeedsEqualHashAndNativeBuild() {
        ImportChecks.sameBuild(source("h", "m", "aarch64", "macos"), source("h", "m", "amd64", "linux"));
        ImportFailure hash = expectThrows(
            ImportFailure.class,
            () -> ImportChecks.sameBuild(source("h1", "m", "a", "o"), source("h2", "m", "a", "o"))
        );
        assertThat(hash.check(), equalTo("same_build"));
        assertThat(hash.status(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportChecks.sameBuild(source("h", "m1", "a", "o"), source("h", "m2", "a", "o")))
                .check(),
            equalTo("same_build")
        );
        // A bundle from before the build hash was written cannot be shown to match.
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportChecks.sameBuild(source(null, "m", "a", "o"), source("h", "m", "a", "o")))
                .check(),
            equalTo("same_build")
        );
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
