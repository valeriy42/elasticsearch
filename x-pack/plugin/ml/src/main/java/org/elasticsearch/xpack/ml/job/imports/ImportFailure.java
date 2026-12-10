/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.rest.RestStatus;

/** A failed import check. The check name is in the message and in the error metadata {@code ml_import_check}. */
public final class ImportFailure extends ElasticsearchStatusException {

    public static final String CHECK_METADATA = "es.ml_import_check";

    private final String check;

    public ImportFailure(String check, RestStatus status, String message) {
        super(check + ": " + message, status);
        this.check = check;
        addMetadata(CHECK_METADATA, check);
    }

    public ImportFailure(String check, RestStatus status, String message, Throwable cause) {
        super(check + ": " + message, status, cause);
        this.check = check;
        addMetadata(CHECK_METADATA, check);
    }

    public String check() {
        return check;
    }
}
