/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.Releasable;

/** Receives bundle entries in order. */
public interface ZipEntrySink {

    /** Queues one entry. {@code onSent} is released once the entry is sent or dropped, and starts the next read. */
    void write(String entryName, BytesReference content, Releasable onSent);

    /** Ends the zip. Entries that were not written are absent. */
    void close();
}
