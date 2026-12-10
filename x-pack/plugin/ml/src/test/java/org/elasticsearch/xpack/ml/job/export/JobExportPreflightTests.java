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
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.CategorizerState;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;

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

    private static final JobExportProbe PROBE = new JobExportProbe("j", "test");

    /** Documents that exist, with write positions in one index: model state first, then categorizer state, as one persist writes them. */
    private static JobExportPreflight.ExistenceChecker checkerWith(Set<String> existing) {
        return (ids, listener) -> listener.onResponse(
            ids.stream().filter(existing::contains).collect(Collectors.toMap(id -> id, id -> new StatePos("i", id.contains("categorizer") ? 100 : 1)))
        );
    }

    private static JobExportConsistency.StateOrder order(boolean laterModelState) {
        return new JobExportConsistency.StateOrder() {
            @Override
            public String writeIndex() {
                return "i";
            }

            @Override
            public void modelStateWrittenBetween(String job, String index, long after, long before, ActionListener<Boolean> l) {
                l.onResponse(laterModelState);
            }
        };
    }

    private static JobExportConsistency.StateOrder nothingBetween() {
        return order(false);
    }

    private static void run(Job job, ModelSnapshot snapshot, boolean open, JobExportPreflight.ExistenceChecker checker, long[] backoffs, ActionListener<JobExportPreflight.StateDocs> l) {
        JobExportPreflight.run(job, snapshot, open, checker, nothingBetween(), new JobExportPreflight.Retry(backoffs, (ms, r) -> r.run()), 0, PROBE, l);
    }

    private static Set<String> categorizerIds(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> CategorizerState.documentId("j", n)).collect(Collectors.toSet());
    }

    public void testJobWithoutCategorizationNeedsOnlyModelState() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 3);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        var docs = safeAwait(
            (ActionListener<JobExportPreflight.StateDocs> l) -> run(ExportTestFixtures.job("j", "s1", false), snapshot, false, checkerWith(existing), new long[0], l)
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
            l -> run(ExportTestFixtures.job("j", "s1", false), snapshot, false, checkerWith(existing), new long[0], l)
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
            l -> run(ExportTestFixtures.job("j", "s1", false), snapshot, false, checkerWith(Set.of()), new long[0], l)
        );
        assertThat(e.getMessage(), containsString("and 80 more"));
    }

    public void testCategorizationJobWithoutCategorizerStateReturns409() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> run(ExportTestFixtures.job("j", "s1", true), snapshot, false, checkerWith(existing), new long[0], l)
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
            (ActionListener<JobExportPreflight.StateDocs> l) -> run(ExportTestFixtures.job("j", "s1", true), snapshot, false, checkerWith(existing), new long[0], l)
        );
        assertThat(docs.categorizerStateDocIds(), hasSize(count));
        assertThat(docs.categorizerStateDocIds().get(0), equalTo(CategorizerState.documentId("j", 1)));
    }

    public void testMissingModelStateIsReportedBeforeCategorizerState() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> run(ExportTestFixtures.job("j", "s1", true), snapshot, false, checkerWith(categorizerIds(3)), new long[0], l)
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
            (ActionListener<JobExportPreflight.StateDocs> l) -> run(ExportTestFixtures.job("j", "s1", true), snapshot, false, counting, new long[0], l)
        );
        assertThat(calls.get(), equalTo(2));
    }

    public void testOpenJobRetriesAMissingModelStateDocumentAndSucceedsWhenItAppears() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var calls = new AtomicInteger();
        var waits = new java.util.ArrayList<Long>();
        JobExportPreflight.ExistenceChecker lagging = (ids, l) -> {
            var present = new HashSet<>(snapshot.stateDocumentIds());
            if (calls.incrementAndGet() < 3) {
                present.remove(snapshot.stateDocumentIds().get(1));
            }
            checkerWith(present).existing(ids, l);
        };
        var retry = new JobExportPreflight.Retry(new long[] { 100, 200, 400 }, (ms, r) -> {
            waits.add(ms);
            r.run();
        });
        var docs = safeAwait(
            (ActionListener<JobExportPreflight.StateDocs> l) -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", false), snapshot, true, lagging, nothingBetween(), retry, 0, PROBE, l
            )
        );
        assertThat(docs.modelStateDocIds(), equalTo(snapshot.stateDocumentIds()));
        assertThat(waits, equalTo(java.util.List.of(100L, 200L)));
    }

    public void testOpenJobAnswers409AfterTheLastRetry() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var waits = new java.util.ArrayList<Long>();
        var retry = new JobExportPreflight.Retry(new long[] { 100, 200, 400 }, (ms, r) -> {
            waits.add(ms);
            r.run();
        });
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", false), snapshot, true, checkerWith(Set.of()), nothingBetween(), retry, 0, PROBE, l
            )
        );
        assertThat(e.status(), equalTo(RestStatus.CONFLICT));
        assertThat(e.getMessage(), containsString("model_state_in_flux"));
        assertThat(waits, equalTo(java.util.List.of(100L, 200L, 400L)));
    }

    public void testClosedJobDoesNotRetry() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 2);
        var retry = new JobExportPreflight.Retry(new long[] { 100 }, (ms, r) -> fail("closed jobs do not retry"));
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", false), snapshot, false, checkerWith(Set.of()), nothingBetween(), retry, 0, PROBE, l
            )
        );
        assertThat(e.status(), equalTo(RestStatus.INTERNAL_SERVER_ERROR));
    }

    public void testCategorizerStateFromALaterPersistAnswers409() {
        var snapshot = ExportTestFixtures.snapshot("j", "s1", 1);
        var existing = new HashSet<>(snapshot.stateDocumentIds());
        existing.addAll(categorizerIds(1));
        JobExportConsistency.StateOrder laterModelState = order(true);
        var e = safeAwaitFailure(
            ElasticsearchStatusException.class,
            JobExportPreflight.StateDocs.class,
            l -> JobExportPreflight.run(
                ExportTestFixtures.job("j", "s1", true),
                snapshot,
                true,
                checkerWith(existing),
                laterModelState,
                new JobExportPreflight.Retry(new long[0], (ms, r) -> r.run()),
                0,
                PROBE,
                l
            )
        );
        assertThat(e.status(), equalTo(RestStatus.CONFLICT));
        assertThat(e.getMessage(), containsString("categorizer_state_in_flux"));
    }
}
