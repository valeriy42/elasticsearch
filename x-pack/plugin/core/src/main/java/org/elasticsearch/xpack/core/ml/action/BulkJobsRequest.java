/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.core.ml.action;

import org.elasticsearch.action.ActionRequest;
import org.elasticsearch.action.ActionRequestValidationException;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.tasks.TaskId;

import java.io.IOException;
import java.util.Map;

/** What a repository export and a repository import of several jobs have in common. The task is cancellable. */
public abstract class BulkJobsRequest extends ActionRequest {

    private final String repository;
    private final String name;
    private final boolean dryRun;
    private boolean shouldStoreResult;

    protected BulkJobsRequest(String repository, String name, boolean dryRun) {
        this.repository = repository;
        this.name = name;
        this.dryRun = dryRun;
    }

    protected BulkJobsRequest(StreamInput in) throws IOException {
        super(in);
        repository = in.readString();
        name = in.readString();
        dryRun = in.readBoolean();
        shouldStoreResult = in.readBoolean();
    }

    @Override
    public void writeTo(StreamOutput out) throws IOException {
        super.writeTo(out);
        out.writeString(repository);
        out.writeString(name);
        out.writeBoolean(dryRun);
        out.writeBoolean(shouldStoreResult);
    }

    public String repository() {
        return repository;
    }

    public String name() {
        return name;
    }

    public boolean dryRun() {
        return dryRun;
    }

    @Override
    public boolean getShouldStoreResult() {
        return shouldStoreResult;
    }

    public void setShouldStoreResult(boolean shouldStoreResult) {
        this.shouldStoreResult = shouldStoreResult;
    }

    @Override
    public ActionRequestValidationException validate() {
        return null;
    }

    @Override
    public Task createTask(long id, String type, String action, TaskId parentTaskId, Map<String, String> headers) {
        return new CancellableTask(id, type, action, "bulk jobs [" + repository + "/" + name + "]", parentTaskId, headers);
    }

    @Nullable
    protected static String optional(Map<String, Object> body, String key) {
        return body.get(key) == null ? null : body.get(key).toString();
    }
}
