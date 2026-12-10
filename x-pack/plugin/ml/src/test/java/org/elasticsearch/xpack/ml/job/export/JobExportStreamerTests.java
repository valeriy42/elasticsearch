/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.hash.MessageDigests;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xcontent.XContentType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

public class JobExportStreamerTests extends ESTestCase {

    /** Records entries. Releases each one at once, or holds it until the test releases it. */
    private static final class RecordingSink implements ZipEntrySink {
        final Map<String, BytesReference> entries = new LinkedHashMap<>();
        final Deque<Releasable> held = new ArrayDeque<>();
        final boolean autoRelease;
        int closeCount;
        int stateEntries;

        RecordingSink(boolean autoRelease) {
            this.autoRelease = autoRelease;
        }

        @Override
        public void write(String entryName, BytesReference content, Releasable onSent) {
            entries.put(entryName, content);
            if (entryName.contains("/state/")) {
                stateEntries++;
            }
            if (autoRelease) {
                onSent.close();
            } else {
                held.add(onSent);
            }
        }

        @Override
        public void close() {
            closeCount++;
        }

        List<String> names() {
            return new ArrayList<>(entries.keySet());
        }
    }

    private static final JobExportStreamer.CategoryReader NO_CATEGORIES = l -> l.onResponse(null);

    private static BytesReference bytes(String s) {
        return new BytesArray(s);
    }

    private static JobExportStreamer.Plan plan(boolean categorization, boolean datafeed, int modelDocs, int categorizerDocs) {
        List<String> model = new ArrayList<>();
        for (int i = 1; i <= modelDocs; i++) {
            model.add("j_model_state_s1#" + i);
        }
        List<String> categorizer = new ArrayList<>();
        for (int i = 1; i <= categorizerDocs; i++) {
            categorizer.add("j_categorizer_state#" + i);
        }
        return new JobExportStreamer.Plan(
            "j",
            "s1",
            categorization,
            bytes("{\"manifest\":1}"),
            bytes("{\"job_id\":\"j\"}"),
            datafeed ? bytes("{\"datafeed_id\":\"df\"}") : null,
            Map.of(),
            bytes("{\"snapshot_id\":\"s1\"}"),
            model,
            categorizer,
            0
        );
    }

    private static JobExportStreamer.StateReader readerOf(Map<String, String> docs) {
        return (id, l) -> l.onResponse(docs.containsKey(id) ? bytes(docs.get(id)) : null);
    }

    private static Map<String, String> docsFor(JobExportStreamer.Plan plan) {
        Map<String, String> docs = new LinkedHashMap<>();
        for (String id : plan.modelStateDocIds()) {
            docs.put(id, "{\"state\":\"" + id + "\"}");
        }
        for (String id : plan.categorizerStateDocIds()) {
            docs.put(id, "{\"state\":\"" + id + "\"}");
        }
        return docs;
    }

    private static JobExportStreamer.SnapshotIdReader snapshotId(String id) {
        return l -> l.onResponse(id);
    }

    private static String sha256(BytesReference content) {
        return MessageDigests.toHexString(MessageDigests.sha256().digest(BytesReference.toBytes(content)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> checksumsOf(RecordingSink sink) {
        var parsed = XContentHelper.convertToMap(sink.entries.get("checksums.json"), false, XContentType.JSON).v2();
        assertThat(parsed.get("algorithm"), equalTo("SHA-256"));
        return (Map<String, String>) parsed.get("checksums");
    }

    public void testEntriesAreWrittenInContractOrderWithChecksumsLast() {
        var plan = plan(true, true, 2, 2);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(
            sink.names(),
            contains(
                "manifest.json",
                "jobs/j/job.json",
                "jobs/j/datafeed.json",
                "jobs/j/snapshot.json",
                "jobs/j/state/model/1.json",
                "jobs/j/state/model/2.json",
                "jobs/j/state/categorizer/1.json",
                "jobs/j/state/categorizer/2.json",
                "checksums.json"
            )
        );
        assertThat(sink.closeCount, equalTo(1));
    }

    private static JobExportStreamer.Plan plan(String snapshotId, Map<String, BytesReference> filters, int categoryChunks, int modelDocs) {
        List<String> model = new ArrayList<>();
        for (int i = 1; i <= modelDocs; i++) {
            model.add("j_model_state_s1#" + i);
        }
        return new JobExportStreamer.Plan(
            "j",
            snapshotId,
            true,
            bytes("{\"manifest\":1}"),
            bytes("{\"job_id\":\"j\"}"),
            null,
            filters,
            snapshotId == null ? null : bytes("{\"snapshot_id\":\"s1\"}"),
            model,
            List.of(),
            categoryChunks
        );
    }

    public void testConfigOnlyJobHasNoSnapshotStateOrCategoryEntryAndNeverReadsTheSnapshotId() {
        var plan = plan(null, Map.of("f1", bytes("{\"items\":[\"a\"]}")), 0, 0);
        var sink = new RecordingSink(true);
        JobExportStreamer.SnapshotIdReader mustNotRun = l -> fail("a job with no snapshot has no categorizer state to compare");
        new JobExportStreamer(plan, sink, readerOf(Map.of()), mustNotRun, NO_CATEGORIES).start();
        assertThat(sink.names(), contains("manifest.json", "jobs/j/job.json", "jobs/j/filters/f1.json", "checksums.json"));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testFiltersComeBeforeTheSnapshotAndCategoryChunksAfterTheState() {
        var plan = plan("s1", new java.util.TreeMap<>(Map.of("f1", bytes("{}"), "f2", bytes("{}"))), 2, 1);
        var sink = new RecordingSink(true);
        List<String> chunks = new ArrayList<>(List.of("{\"category_id\":1}\n", "{\"category_id\":2}\n"));
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), l -> l.onResponse(bytes(chunks.remove(0)))).start();
        assertThat(
            sink.names(),
            contains(
                "manifest.json",
                "jobs/j/job.json",
                "jobs/j/filters/f1.json",
                "jobs/j/filters/f2.json",
                "jobs/j/snapshot.json",
                "jobs/j/state/model/1.json",
                "jobs/j/categories/1.json",
                "jobs/j/categories/2.json",
                "checksums.json"
            )
        );
    }

    public void testMissingCategoryChunkEndsTheStreamWithoutChecksums() {
        var plan = plan("s1", Map.of(), 2, 1);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), l -> l.onResponse(null)).start();
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testDatafeedEntryIsOmittedWithoutDatafeed() {
        var plan = plan(false, false, 1, 0);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(sink.names(), not(hasItem("jobs/j/datafeed.json")));
    }

    public void testChecksumsCoverEveryOtherEntry() {
        var plan = plan(true, true, 3, 1);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), NO_CATEGORIES).start();
        var checksums = checksumsOf(sink);
        assertThat(
            checksums.keySet(),
            equalTo(
                sink.entries.keySet()
                    .stream()
                    .filter(n -> n.equals("checksums.json") == false)
                    .collect(Collectors.toCollection(LinkedHashSet::new))
            )
        );
        for (var entry : checksums.entrySet()) {
            assertThat(entry.getKey(), entry.getValue(), equalTo(sha256(sink.entries.get(entry.getKey()))));
        }
    }

    public void testStateEntryHoldsTheOriginalSource() {
        var plan = plan(false, false, 1, 0);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(sink.entries.get("jobs/j/state/model/1.json").utf8ToString(), equalTo("{\"state\":\"j_model_state_s1#1\"}"));
    }

    public void testNextStateDocumentIsReadOnlyAfterThePreviousEntryIsSent() {
        var plan = plan(false, false, 4, 0);
        var sink = new RecordingSink(false);
        var reads = new AtomicInteger();
        var docs = docsFor(plan);
        JobExportStreamer.StateReader reader = (id, l) -> {
            assertThat("a read started before the previous state entry was sent", reads.get(), equalTo(sink.stateEntries));
            reads.incrementAndGet();
            readerOf(docs).read(id, l);
        };
        new JobExportStreamer(plan, sink, reader, snapshotId("s1"), NO_CATEGORIES).start();
        while (sink.held.isEmpty() == false) {
            sink.held.poll().close();
        }
        assertThat(reads.get(), equalTo(4));
        assertThat(sink.names().get(sink.names().size() - 1), equalTo("checksums.json"));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testSnapshotChangeDuringCategorizationExportCutsTheStream() {
        var plan = plan(true, false, 1, 1);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId("s2"), NO_CATEGORIES).start();
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.names(), hasItem("jobs/j/state/categorizer/1.json"));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testNoCurrentSnapshotAtTheEndAlsoCutsTheStream() {
        var plan = plan(true, false, 1, 1);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), snapshotId(null), NO_CATEGORIES).start();
        assertThat(sink.names(), not(hasItem("checksums.json")));
    }

    public void testSnapshotIsNotCheckedWithoutCategorization() {
        var plan = plan(false, false, 1, 0);
        var sink = new RecordingSink(true);
        JobExportStreamer.SnapshotIdReader mustNotRun = l -> fail("the snapshot ID must not be read");
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), mustNotRun, NO_CATEGORIES).start();
        assertThat(sink.names(), hasItem("checksums.json"));
    }

    public void testSnapshotReadFailureCutsTheStream() {
        var plan = plan(true, false, 1, 1);
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docsFor(plan)), l -> l.onFailure(new IllegalStateException("boom")), NO_CATEGORIES)
            .start();
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testDeletedStateDocumentCutsTheStream() {
        var plan = plan(false, false, 3, 0);
        var docs = docsFor(plan);
        docs.remove("j_model_state_s1#2");
        var sink = new RecordingSink(true);
        new JobExportStreamer(plan, sink, readerOf(docs), snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(sink.names(), hasItem("jobs/j/state/model/1.json"));
        assertThat(sink.names(), not(hasItem("jobs/j/state/model/2.json")));
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testStateReadFailureCutsTheStream() {
        var plan = plan(false, false, 2, 0);
        var sink = new RecordingSink(true);
        var calls = new AtomicInteger();
        JobExportStreamer.StateReader reader = (id, l) -> {
            if (calls.incrementAndGet() == 2) {
                l.onFailure(new IllegalStateException("boom"));
            } else {
                readerOf(docsFor(plan)).read(id, l);
            }
        };
        new JobExportStreamer(plan, sink, reader, snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.stateEntries, equalTo(1));
        assertThat(sink.closeCount, equalTo(1));
    }

    public void testNothingStreamedAfterACutEvenWhenReleasesArriveLate() {
        var plan = plan(false, false, 2, 0);
        var sink = new RecordingSink(false);
        var docs = docsFor(plan);
        docs.remove("j_model_state_s1#2");
        new JobExportStreamer(plan, sink, readerOf(docs), snapshotId("s1"), NO_CATEGORIES).start();
        while (sink.held.isEmpty() == false) {
            sink.held.poll().close();
        }
        assertThat(sink.names(), not(hasItem("checksums.json")));
        assertThat(sink.closeCount, equalTo(1));
        assertThat(sink.names(), hasSize(4));
    }

    public void testAsyncReaderCompletionContinuesTheChain() {
        var plan = plan(false, false, 2, 0);
        var sink = new RecordingSink(true);
        var pending = new AtomicReference<Runnable>();
        var docs = docsFor(plan);
        JobExportStreamer.StateReader reader = (id, l) -> pending.set(() -> readerOf(docs).read(id, l));
        new JobExportStreamer(plan, sink, reader, snapshotId("s1"), NO_CATEGORIES).start();
        assertThat(sink.stateEntries, equalTo(0));
        pending.get().run();
        assertThat(sink.stateEntries, equalTo(1));
        pending.get().run();
        assertThat(sink.names().get(sink.names().size() - 1), equalTo("checksums.json"));
    }
}
