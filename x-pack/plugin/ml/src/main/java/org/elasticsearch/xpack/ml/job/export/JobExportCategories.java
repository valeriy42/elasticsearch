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
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortOrder;
import org.elasticsearch.xpack.core.ml.job.persistence.AnomalyDetectorsIndex;
import org.elasticsearch.xpack.core.ml.job.results.CategoryDefinition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

import static org.elasticsearch.xpack.core.ClientHelper.ML_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;

/**
 * Reads the category definitions of a job in chunks of {@link #CHUNK_DOCS} documents, as one line of {@code _source} per definition.
 * Only definitions with a {@code category_id} up to the {@code total_category_count} of the exported snapshot are read. Higher IDs
 * belong to categories that the categorizer state of the snapshot does not hold.
 */
public final class JobExportCategories implements JobExportStreamer.CategoryReader {

    static final int CHUNK_DOCS = 1000;

    private static final String ID_FIELD = CategoryDefinition.CATEGORY_ID.getPreferredName();

    private final Client client;
    private final String jobId;
    private final long maxCategoryId;
    private Object[] searchAfter;

    public JobExportCategories(Client client, String jobId, long maxCategoryId) {
        this.client = client;
        this.jobId = jobId;
        this.maxCategoryId = maxCategoryId;
    }

    private QueryBuilder query() {
        return QueryBuilders.boolQuery().filter(QueryBuilders.rangeQuery(ID_FIELD).gte(1).lte(maxCategoryId));
    }

    /** The number of definitions that the chunks hold. */
    public void count(ActionListener<Integer> listener) {
        SearchRequest request = new SearchRequest(AnomalyDetectorsIndex.jobResultsAliasedName(jobId)).source(
            new SearchSourceBuilder().size(0).trackTotalHits(true).query(query())
        );
        executeAsyncWithOrigin(
            client,
            ML_ORIGIN,
            TransportSearchAction.TYPE,
            request,
            listener.delegateFailureAndWrap((l, response) -> l.onResponse((int) response.getHits().getTotalHits().value()))
        );
    }

    public static int chunks(int definitions) {
        return (definitions + CHUNK_DOCS - 1) / CHUNK_DOCS;
    }

    @Override
    public void next(ActionListener<BytesReference> listener) {
        SearchSourceBuilder source = new SearchSourceBuilder().size(CHUNK_DOCS).query(query()).sort(ID_FIELD, SortOrder.ASC);
        if (searchAfter != null) {
            source.searchAfter(searchAfter);
        }
        SearchRequest request = new SearchRequest(AnomalyDetectorsIndex.jobResultsAliasedName(jobId)).source(source);
        executeAsyncWithOrigin(client, ML_ORIGIN, TransportSearchAction.TYPE, request, ActionListener.wrap(response -> {
            SearchHit[] hits = response.getHits().getHits();
            if (hits.length == 0) {
                listener.onResponse(null);
                return;
            }
            // The hits are released with the response, so the bytes are copied before the listener returns.
            ByteArrayOutputStream lines = new ByteArrayOutputStream();
            try {
                for (SearchHit hit : hits) {
                    hit.getSourceRef().writeTo(lines);
                    lines.write('\n');
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            searchAfter = hits[hits.length - 1].getSortValues();
            listener.onResponse(new BytesArray(lines.toByteArray()));
        }, listener::onFailure));
    }
}
