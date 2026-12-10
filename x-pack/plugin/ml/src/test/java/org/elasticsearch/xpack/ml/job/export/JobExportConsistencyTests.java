/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.test.ESTestCase;

import java.util.List;

import static org.hamcrest.Matchers.equalTo;

public class JobExportConsistencyTests extends ESTestCase {

    private static JobExportConsistency.Verdict check(List<StatePos> model, List<StatePos> categorizer, boolean laterModelState) {
        JobExportConsistency.StateOrder order = new JobExportConsistency.StateOrder() {
            @Override
            public String writeIndex() {
                return "i";
            }

            @Override
            public void modelStateWrittenBetween(String job, String index, long after, long before, ActionListener<Boolean> listener) {
                listener.onResponse(laterModelState);
            }
        };
        return safeAwait((ActionListener<JobExportConsistency.Verdict> l) -> JobExportConsistency.check("j", model, categorizer, order, l));
    }

    public void testCategorizerStateWrittenRightAfterTheModelStateIsConsistent() {
        assertThat(check(List.of(new StatePos("i", 5), new StatePos("i", 6)), List.of(new StatePos("i", 7)), false), equalTo(JobExportConsistency.Verdict.CONSISTENT));
    }

    public void testCategorizerStateWrittenBeforeTheModelStateIsOlder() {
        assertThat(check(List.of(new StatePos("i", 5)), List.of(new StatePos("i", 3)), false), equalTo(JobExportConsistency.Verdict.STATE_OLDER));
    }

    public void testOneCategorizerDocumentFromAnEarlierPersistMakesTheStateOlder() {
        assertThat(
            check(List.of(new StatePos("i", 5)), List.of(new StatePos("i", 6), new StatePos("i", 4)), false),
            equalTo(JobExportConsistency.Verdict.STATE_OLDER)
        );
    }

    public void testModelStateOfALaterPersistBetweenTheTwoMakesTheStateNewer() {
        assertThat(check(List.of(new StatePos("i", 5)), List.of(new StatePos("i", 9)), true), equalTo(JobExportConsistency.Verdict.STATE_NEWER));
    }

    public void testDocumentsInDifferentIndicesCannotBeOrdered() {
        assertThat(
            check(List.of(new StatePos("a", 5)), List.of(new StatePos("b", 1)), false),
            equalTo(JobExportConsistency.Verdict.INDEX_MISMATCH)
        );
    }

    public void testDocumentsOutsideTheWriteIndexCannotBeOrdered() {
        // A later persist writes its model state to the write index, but overwrites the categorizer document in the old index.
        assertThat(
            check(List.of(new StatePos("old", 5)), List.of(new StatePos("old", 9)), false),
            equalTo(JobExportConsistency.Verdict.INDEX_MISMATCH)
        );
    }

    public void testOtherJobsDocumentsDoNotCountAsModelStateOfThisJob() {
        assertTrue(JobExportConsistency.isModelStateDocIdOfJob("j_model_state_1796935680#2", "j"));
        assertFalse(JobExportConsistency.isModelStateDocIdOfJob("j_categorizer_state#1", "j"));
        assertFalse(JobExportConsistency.isModelStateDocIdOfJob("j_model_state_x_model_state_1796935680#1", "j"));
    }
}
