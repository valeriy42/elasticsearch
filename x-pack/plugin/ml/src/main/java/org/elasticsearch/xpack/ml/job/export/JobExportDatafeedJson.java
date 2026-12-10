/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentFactory;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;

import java.io.IOException;
import java.util.Map;

import static org.elasticsearch.xpack.core.ml.utils.ToXContentParams.EXCLUDE_GENERATED;

public final class JobExportDatafeedJson {

    private static final ToXContent.Params EXCLUDE_GENERATED_PARAMS = new ToXContent.MapParams(Map.of(EXCLUDE_GENERATED, "true"));

    private JobExportDatafeedJson() {}

    /** Returns the put-ready datafeed JSON. {@code query_delay} is always present, so a renamed job keeps its effective delay. */
    public static BytesReference toJson(DatafeedConfig datafeed) throws IOException {
        // exclude_generated omits a query_delay that equals the random default derived from the job ID.
        BytesReference json = XContentHelper.toXContent(datafeed, XContentType.JSON, EXCLUDE_GENERATED_PARAMS, false);
        Map<String, Object> fields = XContentHelper.convertToMap(json, true, XContentType.JSON).v2();
        fields.putIfAbsent(DatafeedConfig.QUERY_DELAY.getPreferredName(), datafeed.getQueryDelay().getStringRep());
        try (XContentBuilder builder = XContentFactory.jsonBuilder()) {
            return BytesReference.bytes(builder.map(fields));
        }
    }
}
