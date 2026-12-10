/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

public class BundleReaderTests extends ESTestCase {

    private static byte[] zip(String... namesAndContents) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < namesAndContents.length; i += 2) {
                zip.putNextEntry(new ZipEntry(namesAndContents[i]));
                zip.write(namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static ImportFailure failure(byte[] zip) {
        return expectThrows(ImportFailure.class, () -> {
            try (BundleReader reader = new BundleReader(new ByteArrayInputStream(zip))) {
                while (reader.next() != null) {
                    // read to the failure
                }
            }
        });
    }

    public void testEntriesAreReadInOrderWithoutTheFirstSegment() throws IOException {
        byte[] zip = zip("j-export/manifest.json", "{}", "j-export/jobs/j/job.json", "{\"a\":1}");
        try (BundleReader reader = new BundleReader(new ByteArrayInputStream(zip))) {
            BundleReader.Entry first = reader.next();
            assertThat(first.name(), equalTo("manifest.json"));
            assertThat(new String(first.content(), StandardCharsets.UTF_8), equalTo("{}"));
            assertThat(first.sha256(), equalTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a"));
            assertThat(reader.next().name(), equalTo("jobs/j/job.json"));
            assertThat(reader.next(), nullValue());
        }
    }

    public void testEntryOfAnotherDirectoryFails() throws IOException {
        ImportFailure e = failure(zip("a-export/manifest.json", "{}", "b-export/job.json", "{}"));
        assertThat(e.check(), equalTo("unexpected_entry"));
        assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
    }

    public void testParentSegmentFails() throws IOException {
        assertThat(failure(zip("a-export/../x.json", "{}")).check(), equalTo("unexpected_entry"));
    }

    public void testEntryWithoutDirectoryFails() throws IOException {
        assertThat(failure(zip("manifest.json", "{}")).check(), equalTo("unexpected_entry"));
    }

    public void testEntryAboveTheLimitFails() throws IOException {
        byte[] big = new byte[BundleReader.MAX_ENTRY_BYTES + 1];
        Arrays.fill(big, (byte) 'x');
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("a-export/big.json"));
            zip.write(big);
            zip.closeEntry();
        }
        ImportFailure e = failure(out.toByteArray());
        assertThat(e.check(), equalTo("entry_too_large"));
    }

    public void testEntryAtTheLimitIsRead() throws IOException {
        byte[] big = new byte[BundleReader.MAX_ENTRY_BYTES];
        Arrays.fill(big, (byte) 'x');
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("a-export/big.json"));
            zip.write(big);
            zip.closeEntry();
        }
        try (BundleReader reader = new BundleReader(new ByteArrayInputStream(out.toByteArray()))) {
            assertThat(reader.next().content().length, equalTo(BundleReader.MAX_ENTRY_BYTES));
        }
    }

    public void testTruncatedZipFails() throws IOException {
        byte[] zip = zip("a-export/manifest.json", randomAlphaOfLength(5000), "a-export/b.json", randomAlphaOfLength(5000));
        byte[] cut = Arrays.copyOf(zip, zip.length / 3);
        assertThat(failure(cut).check(), equalTo("bundle_readable"));
    }

    public void testBytesThatAreNoZipEndTheReadWithoutEntries() throws IOException {
        try (BundleReader reader = new BundleReader(new ByteArrayInputStream(randomByteArrayOfLength(100)))) {
            assertThat(reader.next(), nullValue());
        }
    }
}
