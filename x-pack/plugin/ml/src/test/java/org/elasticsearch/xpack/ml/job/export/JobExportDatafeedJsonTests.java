/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.core.ml.datafeed.DatafeedConfig;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.equalTo;

public class JobExportDatafeedJsonTests extends ESTestCase {

    public void testDefaultQueryDelayIsExported() throws Exception {
        DatafeedConfig datafeed = new DatafeedConfig.Builder("datafeed-j1", "j1").setIndices(List.of("logs-*")).build();
        Map<String, Object> json = parse(datafeed);
        assertThat(json.get("query_delay"), equalTo(datafeed.getQueryDelay().getStringRep()));
        assertThat(json.get("job_id"), equalTo("j1"));
    }

    public void testSetQueryDelayIsExportedOnce() throws Exception {
        DatafeedConfig.Builder builder = new DatafeedConfig.Builder("datafeed-j2", "j2").setIndices(List.of("logs-*"));
        builder.setQueryDelay(TimeValue.timeValueMinutes(7));
        Map<String, Object> json = parse(builder.build());
        assertThat(json.get("query_delay"), equalTo("7m"));
    }

    public void testRenamedJobGetsTheSourceDelay() throws Exception {
        DatafeedConfig source = new DatafeedConfig.Builder("datafeed-a", "a").setIndices(List.of("logs-*")).build();
        Map<String, Object> json = parse(source);
        // put datafeed under another job ID: the exported delay, not a new random default, applies
        DatafeedConfig.Builder target = new DatafeedConfig.Builder("datafeed-b", "b").setIndices(List.of("logs-*"));
        target.setQueryDelay(TimeValue.parseTimeValue((String) json.get("query_delay"), "query_delay"));
        assertThat(target.build().getQueryDelay(), equalTo(source.getQueryDelay()));
    }

    private static Map<String, Object> parse(DatafeedConfig datafeed) throws Exception {
        return XContentHelper.convertToMap(JobExportDatafeedJson.toJson(datafeed), false, XContentType.JSON).v2();
    }
}
