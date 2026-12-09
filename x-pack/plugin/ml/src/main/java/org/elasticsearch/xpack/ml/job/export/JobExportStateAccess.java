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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/** Reads state documents from the state indices under the ML origin. All calls are asynchronous. */
public final class JobExportStateAccess implements JobExportPreflight.ExistenceChecker, JobExportStreamer.StateReader {

    static final int EXISTENCE_BATCH = 500;

    private final Client client;

    public JobExportStateAccess(Client client) {
        this.client = client;
    }

    @Override
    public void existing(List<String> docIds, ActionListener<Set<String>> listener) {
        existingFrom(docIds, 0, new HashSet<>(), listener);
    }

    private void existingFrom(List<String> docIds, int from, Set<String> found, ActionListener<Set<String>> listener) {
        if (from >= docIds.size()) {
            listener.onResponse(found);
            return;
        }
        List<String> batch = docIds.subList(from, Math.min(from + EXISTENCE_BATCH, docIds.size()));
        SearchRequest request = new SearchRequest(AnomalyDetectorsIndex.jobStateIndexPatterns()).source(
            new SearchSourceBuilder().size(batch.size())
                .fetchSource(false)
                .query(QueryBuilders.idsQuery().addIds(batch.toArray(String[]::new)))
        );
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            try {
                for (SearchHit hit : response.getHits().getHits()) {
                    found.add(hit.getId());
                }
            } finally {
                response.decRef();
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
            BytesReference source = null;
            try {
                SearchHit[] hits = response.getHits().getHits();
                if (hits.length > 0) {
                    // The hit is released with the response, so the bytes are copied.
                    source = new BytesArray(BytesReference.toBytes(hits[0].getSourceRef()));
                }
            } finally {
                response.decRef();
            }
            listener.onResponse(source);
        }, listener::onFailure));
    }
}
