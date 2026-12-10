/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.action.ActionListener;

import java.util.Collection;
import java.util.List;

/**
 * Decides whether the categorizer state of an open job was written by the persist that wrote the model state of the exported snapshot.
 * The categorizer document ID has no snapshot ID, so a persist replaces it. The state thread writes one persist in a fixed order: the model
 * state documents, then the categorizer documents. The {@code _seq_no} order of those writes in one state index tells which persist a
 * categorizer document belongs to.
 */
public final class JobExportConsistency {

    public enum Verdict {
        CONSISTENT,
        /** The categorizer documents are from a later persist than the exported snapshot. */
        STATE_NEWER,
        /** The categorizer documents are from an earlier persist than the exported snapshot. */
        STATE_OLDER,
        /**
         * The documents are not all in the current write index of the state indices. {@code _seq_no} does not compare across indices,
         * and after a rollover a later persist writes its model state to the new index while the categorizer document is overwritten in
         * place in the old one, so the check cannot see that persist.
         */
        INDEX_MISMATCH
    }

    /** Asks whether a later persist wrote model state of the job between two writes. */
    public interface StateOrder {
        /** The index that the state write alias points to now, or null if it has none. */
        String writeIndex();

        void modelStateWrittenBetween(String jobId, String index, long afterSeqNo, long beforeSeqNo, ActionListener<Boolean> listener);
    }

    private JobExportConsistency() {}

    public static void check(
        String jobId,
        List<StatePos> modelState,
        Collection<StatePos> categorizerState,
        StateOrder order,
        ActionListener<Verdict> listener
    ) {
        String index = modelState.get(0).index();
        if (index.equals(order.writeIndex()) == false
            || modelState.stream().anyMatch(p -> p.index().equals(index) == false)
            || categorizerState.stream().anyMatch(p -> p.index().equals(index) == false)) {
            listener.onResponse(Verdict.INDEX_MISMATCH);
            return;
        }
        long modelLast = modelState.stream().mapToLong(StatePos::seqNo).max().getAsLong();
        long categorizerFirst = categorizerState.stream().mapToLong(StatePos::seqNo).min().getAsLong();
        long categorizerLast = categorizerState.stream().mapToLong(StatePos::seqNo).max().getAsLong();
        if (categorizerFirst < modelLast) {
            listener.onResponse(Verdict.STATE_OLDER);
            return;
        }
        order.modelStateWrittenBetween(
            jobId,
            index,
            modelLast,
            categorizerLast,
            listener.map(later -> later ? Verdict.STATE_NEWER : Verdict.CONSISTENT)
        );
    }

    /** True for {@code <jobId>_model_state_<snapshotId>#<n>}, false for the documents of a job whose ID extends this one. */
    static boolean isModelStateDocIdOfJob(String docId, String jobId) {
        String prefix = jobId + "_model_state_";
        int hash = docId.lastIndexOf('#');
        return docId.startsWith(prefix) && hash > prefix.length() && docId.substring(prefix.length(), hash).chars().allMatch(Character::isDigit);
    }
}
