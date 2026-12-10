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
import org.elasticsearch.xpack.core.ml.job.config.Job;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.CategorizerState;
import org.elasticsearch.xpack.core.ml.job.process.autodetect.state.ModelSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Checks that the state documents of a snapshot exist before the first byte is sent. It runs existence queries and never reads state.
 */
public final class JobExportPreflight {

    static final int CATEGORIZER_PROBE_BATCH = 50;
    private static final int MAX_REPORTED_MISSING_IDS = 20;

    /** Returns the IDs from {@code docIds} that exist in the state indices, with the position of each write. */
    public interface ExistenceChecker {
        void existing(List<String> docIds, ActionListener<Map<String, StatePos>> listener);
    }

    /**
     * How an open job retries while the state thread is still indexing the model state of the snapshot that the job config already shows.
     *
     * @param backoffMillis wait before each retry, so its length is the retry count
     * @param scheduler     runs the task after the given number of milliseconds
     */
    public record Retry(long[] backoffMillis, BiConsumer<Long, Runnable> scheduler) {}

    /**
     * Document IDs to export, in entry order. The categorizer list is empty for a job without categorization.
     * {@code categorizerPositions} is where the streamer later expects to read each categorizer document.
     */
    public record StateDocs(List<String> modelStateDocIds, List<String> categorizerStateDocIds, Map<String, StatePos> categorizerPositions) {}

    private JobExportPreflight() {}

    /**
     * Fails with 409 if a categorization job has no categorizer state or its categorizer state is not from the exported snapshot. A model
     * state document that is missing fails with 500 for a closed job. An open job retries and then fails with 409, because its state thread
     * can lag behind the job config.
     */
    public static void run(
        Job job,
        ModelSnapshot snapshot,
        boolean jobOpen,
        ExistenceChecker checker,
        JobExportConsistency.StateOrder order,
        Retry retry,
        int attempt,
        JobExportProbe probe,
        ActionListener<StateDocs> listener
    ) {
        List<String> modelIds = snapshot.stateDocumentIds();
        checker.existing(modelIds, listener.delegateFailureAndWrap((l, existing) -> {
            List<String> missing = modelIds.stream().filter(id -> existing.containsKey(id) == false).toList();
            if (missing.isEmpty() == false) {
                probe.modelStateMissing(attempt);
                if (jobOpen == false) {
                    l.onFailure(missingModelState(job, snapshot, missing, RestStatus.INTERNAL_SERVER_ERROR));
                } else if (attempt >= retry.backoffMillis().length) {
                    l.onFailure(missingModelState(job, snapshot, missing, RestStatus.CONFLICT));
                } else {
                    retry.scheduler().accept(retry.backoffMillis()[attempt], () -> run(job, snapshot, true, checker, order, retry, attempt + 1, probe, l));
                }
                return;
            }
            if (job.getAnalysisConfig().getCategorizationFieldName() == null) {
                l.onResponse(new StateDocs(modelIds, List.of(), Map.of()));
                return;
            }
            findCategorizerStateDocIds(job.getId(), checker, l.delegateFailureAndWrap((l2, found) -> {
                if (found.isEmpty()) {
                    l2.onFailure(
                        new ElasticsearchStatusException(
                            "Job [{}] uses categorization but has no categorizer state. "
                                + "Open and close the job to persist it, then export again.",
                            RestStatus.CONFLICT,
                            job.getId()
                        )
                    );
                    return;
                }
                List<String> categorizerIds = List.copyOf(found.keySet());
                if (probe.checkEnabled() == false) {
                    l2.onResponse(new StateDocs(modelIds, categorizerIds, Map.of()));
                    return;
                }
                probe.positions(modelIds.stream().map(existing::get).toList(), found.values());
                JobExportConsistency.check(job.getId(), modelIds.stream().map(existing::get).toList(), found.values(), order, l2.delegateFailureAndWrap((l3, verdict) -> {
                    probe.verdict(verdict);
                    if (verdict != JobExportConsistency.Verdict.CONSISTENT && probe.oracle() == false) {
                        l3.onFailure(
                            new ElasticsearchStatusException(
                                "categorizer_state_in_flux: the categorizer state of job [{}] is not from snapshot [{}] ({}). Retry the export.",
                                RestStatus.CONFLICT,
                                job.getId(),
                                snapshot.getSnapshotId(),
                                verdict
                            )
                        );
                    } else {
                        l3.onResponse(new StateDocs(modelIds, categorizerIds, found));
                    }
                }));
            }));
        }));
    }

    /** Categorizer state IDs count up from 1 until the first missing document, as {@code StateStreamer} reads them. */
    static void findCategorizerStateDocIds(String jobId, ExistenceChecker checker, ActionListener<Map<String, StatePos>> listener) {
        probeCategorizerBatch(jobId, 1, new LinkedHashMap<>(), checker, listener);
    }

    private static void probeCategorizerBatch(
        String jobId,
        int firstDocNum,
        Map<String, StatePos> found,
        ExistenceChecker checker,
        ActionListener<Map<String, StatePos>> listener
    ) {
        List<String> batch = new ArrayList<>(CATEGORIZER_PROBE_BATCH);
        for (int i = 0; i < CATEGORIZER_PROBE_BATCH; i++) {
            batch.add(CategorizerState.documentId(jobId, firstDocNum + i));
        }
        checker.existing(batch, listener.delegateFailureAndWrap((l, existing) -> {
            for (String id : batch) {
                if (existing.containsKey(id) == false) {
                    l.onResponse(found);
                    return;
                }
                found.put(id, existing.get(id));
            }
            probeCategorizerBatch(jobId, firstDocNum + CATEGORIZER_PROBE_BATCH, found, checker, l);
        }));
    }

    private static ElasticsearchStatusException missingModelState(Job job, ModelSnapshot snapshot, List<String> missing, RestStatus status) {
        List<String> ids = missing.stream().limit(MAX_REPORTED_MISSING_IDS).toList();
        String more = missing.size() > ids.size() ? String.format(Locale.ROOT, " and %d more", missing.size() - ids.size()) : "";
        return new ElasticsearchStatusException(
            (status == RestStatus.CONFLICT ? "model_state_in_flux: " : "")
                + "Snapshot [{}] of job [{}] expects {} model state documents. {} are missing: {}{}.",
            status,
            snapshot.getSnapshotId(),
            job.getId(),
            snapshot.getSnapshotDocCount(),
            missing.size(),
            ids,
            more
        );
    }
}
