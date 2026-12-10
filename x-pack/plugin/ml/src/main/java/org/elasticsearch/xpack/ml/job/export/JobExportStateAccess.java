/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.TransportSearchAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.xpack.core.ml.job.persistence.AnomalyDetectorsIndex;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/** Reads state documents from the state indices under the ML origin. All calls are asynchronous. */
public final class JobExportStateAccess
    implements
        JobExportPreflight.ExistenceChecker,
        JobExportConsistency.StateOrder,
        JobExportStreamer.StateReader {

    static final int EXISTENCE_BATCH = 500;

    private final Client client;

    public JobExportStateAccess(Client client) {
        this.client = client;
    }

    @Override
    public void existing(List<String> docIds, ActionListener<Map<String, StatePos>> listener) {
        existingFrom(docIds, 0, new HashMap<>(), listener);
    }

    private void existingFrom(List<String> docIds, int from, Map<String, StatePos> found, ActionListener<Map<String, StatePos>> listener) {
        if (from >= docIds.size()) {
            listener.onResponse(found);
            return;
        }
        List<String> batch = docIds.subList(from, Math.min(from + EXISTENCE_BATCH, docIds.size()));
        SearchRequest request = new SearchRequest(AnomalyDetectorsIndex.jobStateIndexPatterns()).source(
            new SearchSourceBuilder().size(batch.size())
                .fetchSource(false)
                .seqNoAndPrimaryTerm(true)
                .query(QueryBuilders.idsQuery().addIds(batch.toArray(String[]::new)))
        );
        // The search layer releases the response when the listener returns, so the listener must not call decRef.
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            for (SearchHit hit : response.getHits().getHits()) {
                // After a state index rollover a categorizer document can exist in two indices. The newer index holds the live one.
                found.merge(hit.getId(), new StatePos(hit.getIndex(), hit.getSeqNo()), (a, b) -> a.index().compareTo(b.index()) >= 0 ? a : b);
            }
            existingFrom(docIds, from + batch.size(), found, listener);
        }, listener::onFailure));
    }

    @Override
    public void read(String docId, ActionListener<BytesReference> listener) {
        SearchRequest request = new SearchRequest(AnomalyDetectorsIndex.jobStateIndexPatterns()).source(
            new SearchSourceBuilder().size(1).query(QueryBuilders.idsQuery().addIds(docId))
        );
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            SearchHit[] hits = response.getHits().getHits();
            // The hit is released with the response, so the bytes are copied before the listener returns.
            BytesReference source = hits.length == 0 ? null : new BytesArray(BytesReference.toBytes(hits[0].getSourceRef()));
            listener.onResponse(source);
        }, listener::onFailure));
    }

    @Override
    public void modelStateWrittenBetween(String jobId, String index, long afterSeqNo, long beforeSeqNo, ActionListener<Boolean> listener) {
        // The _id prefix also matches the documents of a job whose ID starts with this job's ID plus "_model_state_", so a hit is only a
        // candidate. A page of ten is enough because a persist writes its model state documents in a row.
        SearchRequest request = new SearchRequest(index).source(
            new SearchSourceBuilder().size(10)
                .fetchSource(false)
                .sort("_seq_no")
                .query(
                    QueryBuilders.boolQuery()
                        .filter(QueryBuilders.prefixQuery("_id", jobId + "_model_state_"))
                        .filter(QueryBuilders.rangeQuery("_seq_no").gt(afterSeqNo).lt(beforeSeqNo))
                )
        );
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            boolean found = false;
            for (SearchHit hit : response.getHits().getHits()) {
                found |= JobExportConsistency.isModelStateDocIdOfJob(hit.getId(), jobId);
            }
            listener.onResponse(found);
        }, listener::onFailure));
    }

    @Override
    public void readAt(String docId, StatePos expected, ActionListener<BytesReference> listener) {
        SearchRequest request = new SearchRequest(expected.index()).source(
            new SearchSourceBuilder().size(1).seqNoAndPrimaryTerm(true).query(QueryBuilders.idsQuery().addIds(docId))
        );
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            SearchHit[] hits = response.getHits().getHits();
            if (hits.length == 0) {
                listener.onResponse(null);
            } else if (hits[0].getSeqNo() != expected.seqNo()) {
                listener.onFailure(new JobExportStreamer.StateReplacedException("state document [" + docId + "] was replaced by a later persist"));
            } else {
                listener.onResponse(new BytesArray(BytesReference.toBytes(hits[0].getSourceRef())));
            }
        }, listener::onFailure));
    }
}
