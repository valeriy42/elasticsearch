/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

/** Where a state document was written: its index and its {@code _seq_no}, which orders writes within one single-shard index only. */
public record StatePos(String index, long seqNo) {}
