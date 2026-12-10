/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Reads the entries of a job bundle one at a time. At most one entry is in memory. The first path segment of every entry name
 * ({@code <job_id>-export/}) is dropped, so names are relative to the bundle root.
 */
public final class BundleReader implements EntrySource {

    /** The native code writes documents of at most 16 MiB. */
    public static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;

    public record Entry(String name, byte[] content, String sha256) {}

    private final ZipInputStream zip;
    @Nullable
    private String prefix;

    public BundleReader(InputStream in) {
        this.zip = new ZipInputStream(in);
    }

    /** Returns the next entry, or null after the last one. A damaged zip fails with {@code bundle_readable}. */
    @Override
    @Nullable
    public Entry next() {
        try {
            ZipEntry zipEntry = zip.getNextEntry();
            while (zipEntry != null && zipEntry.isDirectory()) {
                zipEntry = zip.getNextEntry();
            }
            if (zipEntry == null) {
                return null;
            }
            String name = relativeName(zipEntry.getName());
            byte[] content = zip.readNBytes(MAX_ENTRY_BYTES + 1);
            if (content.length > MAX_ENTRY_BYTES) {
                throw new ImportFailure(
                    "entry_too_large",
                    RestStatus.BAD_REQUEST,
                    "entry [" + name + "] is larger than " + MAX_ENTRY_BYTES + " bytes."
                );
            }
            return new Entry(name, content, sha256(content));
        } catch (ChunkedBodyInputStream.BodyEndedException e) {
            throw new ImportFailure("bundle_readable", RestStatus.BAD_REQUEST, "the request body ended early. " + e.getMessage(), e);
        } catch (ZipException e) {
            throw new ImportFailure("bundle_readable", RestStatus.BAD_REQUEST, "the zip is damaged. " + e.getMessage(), e);
        } catch (IOException e) {
            throw new ImportFailure("bundle_readable", RestStatus.BAD_REQUEST, "cannot read the zip. " + e.getMessage(), e);
        }
    }

    /** Reads the rest of the body, so the request stream sees its last chunk. */
    @Override
    public void drain() throws IOException {
        zip.transferTo(OutputStream.nullOutputStream());
    }

    private String relativeName(String zipName) {
        int slash = zipName.indexOf('/');
        if (slash <= 0 || slash == zipName.length() - 1) {
            throw new ImportFailure("unexpected_entry", RestStatus.BAD_REQUEST, "entry name [" + zipName + "] has no directory prefix.");
        }
        String first = zipName.substring(0, slash);
        if (prefix == null) {
            prefix = first;
        } else if (prefix.equals(first) == false) {
            throw new ImportFailure(
                "unexpected_entry",
                RestStatus.BAD_REQUEST,
                "entry [" + zipName + "] is not in the directory [" + prefix + "]."
            );
        }
        String name = zipName.substring(slash + 1);
        for (String segment : name.split("/", -1)) {
            if (segment.isEmpty() || segment.equals("..") || segment.equals(".") || segment.contains("\\")) {
                throw new ImportFailure("unexpected_entry", RestStatus.BAD_REQUEST, "entry name [" + zipName + "] is not valid.");
            }
        }
        return name;
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws IOException {
        zip.close();
    }
}
