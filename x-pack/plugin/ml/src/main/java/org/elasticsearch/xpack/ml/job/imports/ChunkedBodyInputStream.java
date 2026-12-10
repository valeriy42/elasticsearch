/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.ReleasableBytesReference;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.Releasables;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Turns asynchronous request body chunks into a blocking {@link InputStream}.
 * <p>
 * The producer calls {@link #offer} from the network thread. The reader blocks on a thread that may block. The reader asks for the
 * next chunk through {@code requestNext} when it takes a chunk, so at most 2 chunks are held: the one that is read and the one
 * in flight. That is the backpressure.
 */
public final class ChunkedBodyInputStream extends InputStream {

    /** The reader got no chunk, or the body stream ended, before the last chunk. */
    public static final class BodyEndedException extends IOException {
        BodyEndedException(String message) {
            super(message);
        }
    }

    private static final long POLL_MILLIS = 50;

    private record Item(ReleasableBytesReference chunk, boolean last) {}

    private final Runnable requestNext;
    private final long chunkTimeoutMillis;
    private final BlockingQueue<Item> queue = new ArrayBlockingQueue<>(2);
    private boolean closed;
    private volatile boolean streamEnded;
    private volatile boolean overflow;

    @Nullable
    private Item current;
    @Nullable
    private StreamInput currentInput;
    private boolean eof;

    public ChunkedBodyInputStream(Runnable requestNext, long chunkTimeoutMillis) {
        this.requestNext = requestNext;
        this.chunkTimeoutMillis = chunkTimeoutMillis;
    }

    /** Takes ownership of the chunk. It is closed after the reader consumed it, or at once if the stream is closed. */
    public synchronized void offer(ReleasableBytesReference chunk, boolean last) {
        if (closed) {
            chunk.close();
        } else if (queue.offer(new Item(chunk, last)) == false) {
            // The reader requests one chunk at a time. A full queue means the producer ignored that. Dropping data would corrupt the zip.
            overflow = true;
            chunk.close();
        }
    }

    /** Called when the request body stream closes. A reader that waits for more bytes fails. */
    public void streamEnded() {
        streamEnded = true;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        while (current == null) {
            if (eof) {
                return -1;
            }
            takeNext();
        }
        int n = currentInput.read(b, off, len);
        if (currentInput.available() == 0) {
            finishCurrent();
        }
        return n;
    }

    private void takeNext() throws IOException {
        Item item = null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(chunkTimeoutMillis);
        try {
            while (item == null) {
                item = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (item == null && overflow) {
                    throw new BodyEndedException("request body chunks arrived faster than they were requested");
                }
                if (item == null && streamEnded) {
                    throw new BodyEndedException("the request body ended before the last chunk");
                }
                if (item == null && System.nanoTime() - deadline > 0) {
                    throw new BodyEndedException("no request body chunk arrived in " + chunkTimeoutMillis + " ms");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BodyEndedException("interrupted while it waited for the request body");
        }
        if (item.last() == false) {
            requestNext.run();
        }
        if (item.chunk().length() == 0) {
            item.chunk().close();
            eof = item.last();
            return;
        }
        current = item;
        currentInput = item.chunk().streamInput();
    }

    private void finishCurrent() {
        Item done = current;
        current = null;
        currentInput = null;
        done.chunk().close();
        eof = done.last();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        if (current != null) {
            Releasables.closeExpectNoException(current.chunk());
            current = null;
        }
        Item item;
        while ((item = queue.poll()) != null) {
            item.chunk().close();
        }
    }
}
