/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.CategorizerState;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

public class JobExportPreflightTests extends ESTestCase {

    private static JobExportPreflight.ExistenceChecker checkerWith(Set<String> existing) {
        return (ids, listener) -> listener.onResponse(ids.stream().filter(existing::contains).collect(Collectors.toSet()));
    }

    private static Set<String> categorizerIds(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> CategorizerState.documentId("j", n)).collect(Collectors.toSet());
    }

    public void testJobWithoutCategorizationNeedsOnlyModelState() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 3);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        var docs = safeAwait(
            (ActionListener<JobExportPreflight.StateDocs> l) -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", false),
                snapshot,
                checkerWith(existing),
                l
            )
        );
        assertThat(docs.modelStateDocIds(), equalTo(snapshot.stateDocumentIds()));
        assertThat(docs.categorizerStateDocIds(), hasSize(0));
    }

    public void testMissingModelStateReturns500WithTheMissingIds() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 3);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        existing.remove(snapshot.stateDocumentIds().get(1));
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(ExportTestFixtures.job("j", "s1", false), snapshot, checkerWith(existing), l)
        );
        assertThat(e.status(), equalTo(RestStatus.INTERNAL_SERVER_ERROR));
        assertThat(e.getMessage(), containsString("j_model_state_s1#2"));
        assertThat(e.getMessage(), not(containsString("j_model_state_s1#1")));
    }

    public void testManyMissingIdsAreCappedInTheMessage() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 100);
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(ExportTestFixtures.job("j", "s1", false), snapshot, checkerWith(Set.of()), l)
        );
        assertThat(e.getMessage(), containsString("and 80 more"));
    }

    public void testCategorizationJobWithoutCategorizerStateReturns409() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(ExportTestFixtures.job("j", "s1", true), snapshot, checkerWith(existing), l)
        );
        assertThat(e.status(), equalTo(RestStatus.CONFLICT));
    }

    public void testCategorizerStateCountsUpToTheFirstGapAcrossProbeBatches() {
        int count = JobExportPreflight.CATEGORIZER_PROBE_BATCH + 7;
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 1);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        existing.addAll(categorizerIds(count));
        existing.add(CategorizerState.documentId("j", count + 2)); // after a gap, so not exported
        var docs = safeAwait(
            (ActionListener<JobExportPreflight.StateDocs> l) -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", true),
                snapshot,
                checkerWith(existing),
                l
            )
        );
        assertThat(docs.categorizerStateDocIds(), hasSize(count));
        assertThat(docs.categorizerStateDocIds().get(0), equalTo(CategorizerState.documentId("j", 1)));
    }

    public void testMissingModelStateIsReportedBeforeCategorizerState() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(ExportTestFixtures.job("j", "s1", true), snapshot, checkerWith(categorizerIds(3)), l)
        );
        assertThat(e.status(), equalTo(RestStatus.INTERNAL_SERVER_ERROR));
    }

    public void testExistenceIsAskedOnceForTheModelStateAndOncePerProbeBatch() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var calls = new AtomicInteger();
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        existing.addAll(categorizerIds(1));
        JobExportPreflight.ExistenceChecker counting = (ids, l) -> {
            calls.incrementAndGet();
            checkerWith(existing).existing(ids, l);
        };
        safeAwait(
            (ActionListener<JobExportPreflight.StateDocs> l) -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", true),
                snapshot,
                counting,
                l
            )
        );
        assertThat(calls.get(), equalTo(2));
    }
}
