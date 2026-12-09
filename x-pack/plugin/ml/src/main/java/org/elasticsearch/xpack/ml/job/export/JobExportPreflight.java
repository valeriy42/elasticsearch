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
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Checks that the state documents of a snapshot exist before the first byte is sent. It runs existence queries and never reads state.
 */
public final class JobExportPreflight {

    static final int CATEGORIZER_PROBE_BATCH = 50;
    private static final int MAX_REPORTED_MISSING_IDS = 20;

    /** Returns the IDs from {@code docIds} that exist in the state indices. */
    public interface ExistenceChecker {
        void existing(List<String> docIds, ActionListener<Set<String>> listener);
    }

    /** Document IDs to export, in entry order. The categorizer list is empty for a job without categorization. */
    public record StateDocs(List<String> modelStateDocIds, List<String> categorizerStateDocIds) {}

    private JobExportPreflight() {}

    /**
     * Fails with 500 and the missing IDs if a model state document is gone, and with 409 if a categorization job has no categorizer state.
     */
    public static void run(Job job, ModelSnapshot snapshot, ExistenceChecker checker, ActionListener<StateDocs> listener) {
        List<String> modelIds = snapshot.stateDocumentIds();
        checker.existing(modelIds, listener.delegateFailureAndWrap((l, existing) -> {
            List<String> missing = modelIds.stream().filter(id -> existing.contains(id) == false).toList();
            if (missing.isEmpty() == false) {
                l.onFailure(missingModelState(job, snapshot, missing));
                return;
            }
            if (job.getAnalysisConfig().getCategorizationFieldName() == null) {
                l.onResponse(new StateDocs(modelIds, List.of()));
                return;
            }
            findCategorizerStateDocIds(job.getId(), checker, l.delegateFailureAndWrap((l2, categorizerIds) -> {
                if (categorizerIds.isEmpty()) {
                    l2.onFailure(
                        new ElasticsearchStatusException(
                            "Job [{}] uses categorization but has no categorizer state. "
                                + "Open and close the job to persist it, then export again.",
                            RestStatus.CONFLICT,
                            job.getId()
                        )
                    );
                } else {
                    l2.onResponse(new StateDocs(modelIds, categorizerIds));
                }
            }));
        }));
    }

    /** Categorizer state IDs count up from 1 until the first missing document, as {@code StateStreamer} reads them. */
    static void findCategorizerStateDocIds(String jobId, ExistenceChecker checker, ActionListener<List<String>> listener) {
        probeCategorizerBatch(jobId, 1, new ArrayList<>(), checker, listener);
    }

    private static void probeCategorizerBatch(
        String jobId,
        int firstDocNum,
        List<String> found,
        ExistenceChecker checker,
        ActionListener<List<String>> listener
    ) {
        List<String> batch = new ArrayList<>(CATEGORIZER_PROBE_BATCH);
        for (int i = 0; i < CATEGORIZER_PROBE_BATCH; i++) {
            batch.add(CategorizerState.documentId(jobId, firstDocNum + i));
        }
        checker.existing(batch, listener.delegateFailureAndWrap((l, existing) -> {
            for (String id : batch) {
                if (existing.contains(id) == false) {
                    l.onResponse(found);
                    return;
                }
                found.add(id);
            }
            probeCategorizerBatch(jobId, firstDocNum + CATEGORIZER_PROBE_BATCH, found, checker, l);
        }));
    }

    private static ElasticsearchStatusException missingModelState(Job job, ModelSnapshot snapshot, List<String> missing) {
        List<String> ids = missing.stream().limit(MAX_REPORTED_MISSING_IDS).toList();
        String more = missing.size() > ids.size() ? String.format(Locale.ROOT, " and %d more", missing.size() - ids.size()) : "";
        return new ElasticsearchStatusException(
            "Snapshot [{}] of job [{}] expects {} model state documents. {} are missing: {}{}.",
            RestStatus.INTERNAL_SERVER_ERROR,
            snapshot.getSnapshotId(),
            job.getId(),
            snapshot.getSnapshotDocCount(),
            missing.size(),
            ids,
            more
        );
    }
}
