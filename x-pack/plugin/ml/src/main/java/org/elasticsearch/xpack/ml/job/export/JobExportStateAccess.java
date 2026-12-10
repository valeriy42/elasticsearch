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
import java.util.function.Supplier;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/** Reads state documents from the state indices under the ML origin. All calls are asynchronous. */
public final class JobExportStateAccess
    implements
        JobExportPreflight.ExistenceChecker,
        JobExportConsistency.StateOrder,
        JobExportStreamer.StateReader {

    static final int EXISTENCE_BATCH = 500;
    static final int MAX_DOCS_BETWEEN = 1000;

    private final Client client;
    private final Supplier<String> writeIndex;

    public JobExportStateAccess(Client client, Supplier<String> writeIndex) {
        this.client = client;
        this.writeIndex = writeIndex;
    }

    @Override
    public String writeIndex() {
        return writeIndex.get();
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
        long between = beforeSeqNo - afterSeqNo - 1;
        if (between <= 0) {
            listener.onResponse(false);
            return;
        }
        if (between > MAX_DOCS_BETWEEN) {
            // So many writes by other persists between the two cannot be told apart from a later persist of this job.
            listener.onResponse(true);
            return;
        }
        // _seq_no is dense within a shard, so the range holds at most {@code between} documents. A job's model state documents are found
        // by ID because _id does not support prefix queries.
        SearchRequest request = new SearchRequest(index).source(
            new SearchSourceBuilder().size((int) between)
                .fetchSource(false)
                .query(QueryBuilders.rangeQuery("_seq_no").gt(afterSeqNo).lt(beforeSeqNo))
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
