/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.ReleasableBytesReference;
import org.elasticsearch.core.AbstractRefCounted;
import org.elasticsearch.test.ESTestCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

public class ChunkedBodyInputStreamTests extends ESTestCase {

    /** A chunk that counts how often it is released. */
    private static final class Chunk {
        final AtomicInteger releases = new AtomicInteger();
        final ReleasableBytesReference bytes;

        Chunk(String text) {
            bytes = new ReleasableBytesReference(new BytesArray(text), AbstractRefCounted.of(releases::incrementAndGet));
        }
    }

    private static Chunk chunk(String text) {
        return new Chunk(text);
    }

    public void testChunksAreReadInOrderAndReleased() throws IOException {
        List<Chunk> chunks = List.of(chunk("abc"), chunk(""), chunk("defgh"), chunk("ij"));
        List<ChunkedBodyInputStream> holder = new ArrayList<>();
        AtomicInteger requested = new AtomicInteger();
        AtomicInteger offered = new AtomicInteger();
        // The producer answers each request with the next chunk, as the network layer does. The first request is the start.
        Runnable requestNext = () -> {
            requested.incrementAndGet();
            int i = offered.getAndIncrement();
            if (i < chunks.size()) {
                holder.get(0).offer(chunks.get(i).bytes, i == chunks.size() - 1);
            }
        };
        ChunkedBodyInputStream in = new ChunkedBodyInputStream(requestNext, 5_000);
        holder.add(in);
        requestNext.run();
        assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8), equalTo("abcdefghij"));
        for (Chunk c : chunks) {
            assertThat(c.releases.get(), equalTo(1));
        }
        // One request for the first chunk and one for each later chunk that is not the last. Never more than 1 chunk ahead.
        assertThat(requested.get(), equalTo(chunks.size()));
        assertThat(in.read(), equalTo(-1));
    }

    public void testReaderOnAnotherThreadSeesChunksFromTheProducer() throws Exception {
        ChunkedBodyInputStream[] in = new ChunkedBodyInputStream[1];
        AtomicInteger requested = new AtomicInteger();
        in[0] = new ChunkedBodyInputStream(requested::incrementAndGet, 5_000);
        Thread reader = new Thread(() -> {
            try {
                assertThat(new String(in[0].readAllBytes(), StandardCharsets.UTF_8), equalTo("onetwo"));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        reader.start();
        in[0].offer(chunk("one").bytes, false);
        assertBusy(() -> assertThat(requested.get(), greaterThanOrEqualTo(1)));
        in[0].offer(chunk("two").bytes, true);
        reader.join(10_000);
        assertFalse(reader.isAlive());
        assertThat(requested.get(), lessThanOrEqualTo(2));
    }

    public void testEndOfStreamBeforeTheLastChunkFailsTheReader() {
        ChunkedBodyInputStream in = new ChunkedBodyInputStream(() -> {}, 60_000);
        in.offer(chunk("abc").bytes, false);
        in.streamEnded();
        IOException e = expectThrows(IOException.class, in::readAllBytes);
        assertThat(e.getMessage(), equalTo("the request body ended before the last chunk"));
    }

    public void testNoChunkInTimeFailsTheReader() {
        ChunkedBodyInputStream in = new ChunkedBodyInputStream(() -> {}, 100);
        expectThrows(ChunkedBodyInputStream.BodyEndedException.class, in::read);
    }

    public void testCloseReleasesQueuedAndLaterChunks() {
        ChunkedBodyInputStream in = new ChunkedBodyInputStream(() -> {}, 100);
        Chunk queued = chunk("abc");
        Chunk later = chunk("def");
        in.offer(queued.bytes, false);
        in.close();
        in.offer(later.bytes, false);
        assertThat(queued.releases.get(), equalTo(1));
        assertThat(later.releases.get(), equalTo(1));
    }

    public void testChunkAboveTheRequestedAmountIsNotDroppedSilently() {
        ChunkedBodyInputStream in = new ChunkedBodyInputStream(() -> {}, 60_000);
        in.offer(chunk("a").bytes, false);
        in.offer(chunk("b").bytes, false);
        Chunk third = chunk("c");
        in.offer(third.bytes, false);
        assertThat(third.releases.get(), equalTo(1));
        // The reader gets the 2 queued chunks and then the failure, never a body with a hole.
        IOException e = expectThrows(IOException.class, in::readAllBytes);
        assertThat(e.getMessage(), equalTo("request body chunks arrived faster than they were requested"));
    }
}
