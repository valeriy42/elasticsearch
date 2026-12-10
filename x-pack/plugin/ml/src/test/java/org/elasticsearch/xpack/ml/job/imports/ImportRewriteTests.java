/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.test.ESTestCase;

import java.util.Map;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

public class ImportRewriteTests extends ESTestCase {

    public void testDatafeedIdFollowsTheJobOnlyWhenItWasDerivedFromIt() {
        assertThat(ImportRewrite.targetDatafeedId("datafeed-a", "a", "b"), equalTo("datafeed-b"));
        assertThat(ImportRewrite.targetDatafeedId("my-feed", "a", "b"), equalTo("my-feed"));
        assertThat(ImportRewrite.targetDatafeedId("datafeed-a", "a", "a"), equalTo("datafeed-a"));
    }

    public void testStateDocumentIdKeepsEverythingAfterTheJobId() {
        assertThat(ImportRewrite.stateDocId("a_model_state_123#4", "a", "b-copy"), equalTo("b-copy_model_state_123#4"));
        assertThat(ImportRewrite.stateDocId("a_categorizer_state#1", "a", "b"), equalTo("b_categorizer_state#1"));
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportRewrite.stateDocId("x_model_state_1#1", "a", "b")).check(),
            equalTo("state_doc_id")
        );
        assertThat(
            expectThrows(ImportFailure.class, () -> ImportRewrite.stateDocId("ab_model_state_1#1", "a", "b")).check(),
            equalTo("state_doc_id")
        );
    }

    @SuppressWarnings("unchecked")
    public void testSnapshotRewriteTouchesOnlyTheThreeJobIdFields() {
        Map<String, Object> snapshot = Map.of(
            "job_id",
            "a",
            "snapshot_id",
            "1",
            "description",
            "state of a",
            "model_size_stats",
            Map.of("job_id", "a", "model_bytes", 10),
            "quantiles",
            Map.of("job_id", "a", "quantile_state", "a-state")
        );
        Map<String, Object> out = ImportRewrite.snapshot(snapshot, "b");
        assertThat(out.get("job_id"), equalTo("b"));
        assertThat(((Map<String, Object>) out.get("model_size_stats")).get("job_id"), equalTo("b"));
        assertThat(((Map<String, Object>) out.get("model_size_stats")).get("model_bytes"), equalTo(10));
        assertThat(((Map<String, Object>) out.get("quantiles")).get("job_id"), equalTo("b"));
        assertThat(((Map<String, Object>) out.get("quantiles")).get("quantile_state"), equalTo("a-state"));
        assertThat(out.get("description"), equalTo("state of a"));
        assertThat(snapshot.get("job_id"), equalTo("a"));
    }

    public void testJobAndDatafeedConfigGetTheTargetIds() {
        Map<String, Object> job = ImportRewrite.jobConfig(Map.of("job_id", "a", "description", "d"), "b", Map.of("k", "v"));
        assertThat(job.get("job_id"), equalTo("b"));
        assertThat(job.get("description"), equalTo("d"));
        assertThat(job.get("custom_settings"), equalTo(Map.of("k", "v")));
        Map<String, Object> feed = ImportRewrite.datafeedConfig(
            Map.of("datafeed_id", "datafeed-a", "job_id", "a", "query_delay", "90s"),
            "datafeed-b",
            "b"
        );
        assertThat(feed.get("datafeed_id"), equalTo("datafeed-b"));
        assertThat(feed.get("job_id"), equalTo("b"));
        assertThat(feed.get("query_delay"), equalTo("90s"));
        assertThat(feed, not(hasKey("missing")));
    }
}
