/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.blobstore.fs.FsBlobStore;
import org.elasticsearch.common.blobstore.support.BlobMetadata;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.core.ml.action.ImportJobAction;
import org.elasticsearch.xpack.ml.job.export.BlobEntrySink;
import org.elasticsearch.xpack.ml.job.export.JobExportStreamer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** Evidence for spike elastic-workspace-prmu. Not for merge. Blob store here is a plain {@link FsBlobStore}. */
public class RepositoryBundleTransportTests extends ESTestCase {

    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    private FsBlobStore store;
    private BlobPath root;

    @org.junit.Before
    public void openStore() throws Exception {
        store = new FsBlobStore(randomIntBetween(1, 8) * 1024, createTempDir(), false);
        root = BlobPath.EMPTY.add("ml-bundles");
    }

    @org.junit.After
    public void closeStore() throws Exception {
        store.close();
    }

    private void writeAll(BlobPath at, TestBundle bundle, boolean withMarker) {
        BlobEntrySink sink = new BlobEntrySink(store, at, PURPOSE);
        for (var e : bundle.entries.entrySet()) {
            if (withMarker == false && e.getKey().equals("checksums.json")) {
                continue;
            }
            sink.write(e.getKey(), new BytesArray(e.getValue()), () -> {});
        }
    }

    private ImportJobAction.Response importFrom(BlobPath at, JobImporterTests.FakeTarget target) throws IOException {
        return new JobImporter(target).run(new BlobBundleSource(store, at, PURPOSE), null);
    }

    public void testImportFromBlobsGivesTheSameWritesAsImportFromZip() throws IOException {
        TestBundle bundle = new TestBundle(true, true, 3);
        JobImporterTests.FakeTarget fromZip = new JobImporterTests.FakeTarget();
        ImportJobAction.Response zipResponse = new JobImporter(fromZip).run(new java.io.ByteArrayInputStream(bundle.zip()), null);

        BlobPath at = root.add("export-1");
        writeAll(at, bundle, true);
        JobImporterTests.FakeTarget fromBlobs = new JobImporterTests.FakeTarget();
        ImportJobAction.Response blobResponse = importFrom(at, fromBlobs);

        assertThat(fromBlobs.calls, equalTo(fromZip.calls));
        assertThat(blobResponse.getJobId(), equalTo(zipResponse.getJobId()));
        assertThat(fromBlobs.written.keySet(), equalTo(fromZip.written.keySet()));
        for (var e : fromZip.written.entrySet()) {
            assertTrue(Arrays.equals(e.getValue(), fromBlobs.written.get(e.getKey())));
        }
    }

    public void testHalfWrittenExportHasNoMarkerAndImportFailsBeforeAnyWrite() throws IOException {
        BlobPath at = root.add("half");
        writeAll(at, new TestBundle(false, false, 2), false);
        JobImporterTests.FakeTarget target = new JobImporterTests.FakeTarget();
        ImportFailure failure = expectThrows(ImportFailure.class, () -> importFrom(at, target));
        assertThat(failure.getMessage(), org.hamcrest.Matchers.containsString("checksums.json"));
        assertThat(target.calls, hasSize(0));
    }

    public void testMissingMiddleBlobIsFoundAfterTheFirstWrite() throws IOException {
        BlobPath at = root.add("hole");
        writeAll(at, new TestBundle(false, false, 3), true);
        BlobContainer state = store.blobContainer(at.add("jobs").add("src-job").add("state").add("model"));
        state.deleteBlobsIgnoringIfNotExists(PURPOSE, List.of("2.json").iterator());
        JobImporterTests.FakeTarget target = new JobImporterTests.FakeTarget();
        ImportFailure failure = expectThrows(ImportFailure.class, () -> importFrom(at, target));
        assertThat(failure.getMessage(), org.hamcrest.Matchers.containsString("2.json"));
        assertTrue("the zip importer also fails after the first write", target.calls.isEmpty() == false);
    }

    public void testListDeleteAndRetentionInputs() throws IOException {
        writeAll(root.add("a"), new TestBundle(false, false, 1), true);
        writeAll(root.add("b"), new TestBundle(false, false, 1), false);
        BlobContainer base = store.blobContainer(root);
        Map<String, BlobContainer> children = base.children(PURPOSE);
        assertThat(children.keySet(), org.hamcrest.Matchers.containsInAnyOrder("a", "b"));
        List<String> complete = new ArrayList<>();
        for (var c : children.entrySet()) {
            if (c.getValue().blobExists(PURPOSE, "checksums.json")) {
                complete.add(c.getKey());
            }
        }
        assertThat(complete, contains("a"));
        // The only per-blob fields a listing returns. A retention rule needs the export time from the manifest.
        assertThat(
            Arrays.stream(BlobMetadata.class.getRecordComponents()).map(c -> c.getName()).toList(),
            contains("name", "length")
        );
        children.get("a").delete(PURPOSE);
        assertThat(base.children(PURPOSE).keySet(), contains("b"));
    }

    public void testTwoWritersToOneNameOnlyOneWins() throws Exception {
        BlobPath at = root.add("same-name");
        TestBundle first = new TestBundle(false, false, 2);
        TestBundle second = new TestBundle(false, false, 2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (TestBundle b : List.of(first, second)) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    writeAll(at, b, true);
                    won.incrementAndGet();
                } catch (Exception e) {
                    assertTrue(e.getCause() instanceof FileAlreadyExistsException);
                    lost.incrementAndGet();
                }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) {
            t.join();
        }
        assertThat(won.get() + lost.get(), equalTo(2));
        assertThat("exactly one writer claims the name through manifest.json", won.get(), equalTo(1));
        // The winner's bundle is complete and consistent.
        importFrom(at, new JobImporterTests.FakeTarget());
    }

    /** Sizes in MiB from {@code -Dtests.prototype.sizes=100,1024,2048}. Results are appended to {@code -Dtests.prototype.out}. */
    public void testThroughputAndHeapOfStateOnFs() throws Exception {
        String sizes = System.getProperty("tests.prototype.sizes");
        String out = System.getProperty("tests.prototype.out");
        assumeTrue("set tests.prototype.sizes to run", sizes != null && out != null);
        for (String s : sizes.split(",")) {
            measure(Integer.parseInt(s.trim()), Path.of(out));
        }
    }

    private void measure(int stateMib, Path out) throws Exception {
        final int docBytes = 16 * 1024 * 1024 - 64;
        final int docs = Math.max(1, stateMib / 16 + (stateMib % 16 == 0 ? 0 : 1));
        byte[] template = new byte[docBytes];
        Arrays.fill(template, (byte) 'a');
        byte[] head = "{\"compressed\":[\"".getBytes(StandardCharsets.UTF_8);
        byte[] tail = "\"]}".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(head, 0, template, 0, head.length);
        System.arraycopy(tail, 0, template, template.length - tail.length, tail.length);

        TestBundle small = new TestBundle(false, false, docs);
        List<String> docIds = new ArrayList<>();
        for (int i = 1; i <= docs; i++) {
            docIds.add("src-job_model_state_s1#" + i);
        }
        BlobPath at = root.add("big-" + stateMib);
        long[] maxLive = new long[1];
        Runtime rt = Runtime.getRuntime();

        JobExportStreamer.Plan plan = new JobExportStreamer.Plan(
            "src-job",
            "s1",
            false,
            new BytesArray(small.entries.get("manifest.json")),
            new BytesArray(small.entries.get(small.name("job.json"))),
            null,
            new BytesArray(small.entries.get(small.name("snapshot.json"))),
            docIds,
            List.of(),
            java.util.Map.of()
        );
        AtomicInteger read = new AtomicInteger();
        JobExportStreamer.StateReader reader = (id, l) -> {
            l.onResponse(new BytesArray(template.clone()));
            if (read.incrementAndGet() % 2 == 0) {
                System.gc();
                maxLive[0] = Math.max(maxLive[0], rt.totalMemory() - rt.freeMemory());
            }
        };
        long t0 = System.nanoTime();
        new JobExportStreamer(plan, new BlobEntrySink(store, at, PURPOSE), reader, l -> l.onResponse("s1"), new org.elasticsearch.xpack.ml.job.export.JobExportProbe("src-job", "test")).start();
        long exportNs = System.nanoTime() - t0;
        long exportLive = maxLive[0];

        // A pass that reads every blob once and checks it against checksums.json, before the first write on the target.
        maxLive[0] = 0;
        t0 = System.nanoTime();
        long verified = verifyAll(at, docs, maxLive, rt);
        long verifyNs = System.nanoTime() - t0;
        long verifyLive = maxLive[0];

        maxLive[0] = 0;
        JobImporterTests.FakeTarget target = new JobImporterTests.FakeTarget();
        target.keepState = false;
        t0 = System.nanoTime();
        new JobImporter(target).run(new BlobBundleSource(store, at, PURPOSE), null);
        long importNs = System.nanoTime() - t0;
        System.gc();
        long importLive = rt.totalMemory() - rt.freeMemory();

        double gib = target.stateBytes / (double) (1L << 30);
        String line = String.format(
            java.util.Locale.ROOT,
            "fs state_mib=%d docs=%d state_bytes=%d max_heap_mib=%d export_s=%.1f export_s_per_gib=%.1f export_max_live_mib=%d "
                + "verify_s=%.1f verify_s_per_gib=%.1f verify_max_live_mib=%d import_s=%.1f import_s_per_gib=%.1f import_end_live_mib=%d verified_bytes=%d%n",
            stateMib,
            docs,
            target.stateBytes,
            rt.maxMemory() >> 20,
            exportNs / 1e9,
            exportNs / 1e9 / gib,
            exportLive >> 20,
            verifyNs / 1e9,
            verifyNs / 1e9 / gib,
            verifyLive >> 20,
            importNs / 1e9,
            importNs / 1e9 / gib,
            importLive >> 20,
            verified
        );
        Files.writeString(out, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        store.blobContainer(at).delete(PURPOSE);
    }

    private long verifyAll(BlobPath at, int docs, long[] maxLive, Runtime rt) throws Exception {
        long bytes = 0;
        List<String> names = new ArrayList<>(List.of("manifest.json", "jobs/src-job/job.json", "jobs/src-job/snapshot.json"));
        for (int i = 1; i <= docs; i++) {
            names.add("jobs/src-job/state/model/" + i + ".json");
        }
        int n = 0;
        for (String name : names) {
            int slash = name.lastIndexOf('/');
            BlobPath p = at;
            for (String seg : name.substring(0, slash < 0 ? 0 : slash).split("/")) {
                if (seg.isEmpty() == false) {
                    p = p.add(seg);
                }
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = store.blobContainer(p).readBlob(PURPOSE, name.substring(slash + 1))) {
                byte[] buf = new byte[256 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) {
                    md.update(buf, 0, r);
                    bytes += r;
                }
            }
            if (++n % 2 == 0) {
                System.gc();
                maxLive[0] = Math.max(maxLive[0], rt.totalMemory() - rt.freeMemory());
            }
        }
        return bytes;
    }
}
