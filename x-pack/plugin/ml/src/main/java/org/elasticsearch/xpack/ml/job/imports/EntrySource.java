/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.core.Nullable;

import java.io.Closeable;
import java.io.IOException;

/** Hands the entries of one job bundle to the importer in bundle order. POC for the seam of decision Q12. */
public interface EntrySource extends Closeable {

    /** Returns the next entry, or null after the last one. */
    @Nullable
    BundleReader.Entry next();

    /** Consumes whatever remains of the transport after the last entry. */
    default void drain() throws IOException {}
}
