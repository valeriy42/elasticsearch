/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.core.CheckedConsumer;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.rest.ChunkedRestResponseBodyPart;
import org.elasticsearch.rest.ChunkedZipResponse;

import java.io.IOException;
import java.io.Writer;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** A {@link ZipEntrySink} that sends entries as UTF-8 JSON through a {@link ChunkedZipResponse}. */
public final class ChunkedZipSink implements ZipEntrySink {

    private final ChunkedZipResponse zipResponse;

    public ChunkedZipSink(ChunkedZipResponse zipResponse) {
        this.zipResponse = Objects.requireNonNull(zipResponse);
    }

    @Override
    public void write(String entryName, BytesReference content, Releasable onSent) {
        // The response keeps every sent part reachable until it ends, so the part must not hold the content after it is written.
        AtomicReference<BytesReference> unwritten = new AtomicReference<>(content);
        Iterator<CheckedConsumer<Writer, IOException>> chunks = List.<CheckedConsumer<Writer, IOException>>of(
            writer -> writer.write(unwritten.getAndSet(null).utf8ToString())
        ).iterator();
        zipResponse.newEntryListener(entryName, onSent).onResponse(ChunkedRestResponseBodyPart.fromTextChunks("application/json", chunks));
    }

    @Override
    public void close() {
        zipResponse.close();
    }
}
