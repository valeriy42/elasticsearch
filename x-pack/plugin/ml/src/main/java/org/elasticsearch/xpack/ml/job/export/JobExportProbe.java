/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.export;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * POC measurement hook for spike elastic-workspace-8l3d. Evidence only, never merged. It logs one line per event with the request's
 * {@code X-Opaque-Id}. With {@code -Dpadj.export.oracle=true} the check logs its verdict and the export goes on, so a client can compare
 * the verdict with the content of the bundle.
 */
public final class JobExportProbe {

    private static final Logger logger = LogManager.getLogger("padj.probe");
    public static final boolean ORACLE = Boolean.getBoolean("padj.export.oracle");

    private static final boolean CHECK_ENABLED = "off".equals(System.getProperty("padj.export.check")) == false;

    private final String jobId;
    private final String requestId;
    private final long startNanos = System.nanoTime();

    public JobExportProbe(String jobId, String requestId) {
        this.jobId = jobId;
        this.requestId = requestId;
    }

    /** {@code -Dpadj.export.check=off} runs the stock export for the latency baseline. */
    public boolean checkEnabled() {
        return CHECK_ENABLED;
    }

    public boolean oracle() {
        return ORACLE;
    }

    public void modelStateMissing(int attempt) {
        log("model_missing", "attempt=" + attempt);
    }

    public void positions(java.util.List<StatePos> model, java.util.Collection<StatePos> categorizer) {
        long modelLast = model.stream().mapToLong(StatePos::seqNo).max().orElse(-1);
        long catFirst = categorizer.stream().mapToLong(StatePos::seqNo).min().orElse(-1);
        long catLast = categorizer.stream().mapToLong(StatePos::seqNo).max().orElse(-1);
        log("positions", "model_last=" + modelLast + " cat_first=" + catFirst + " cat_last=" + catLast + " gap=" + (catFirst - modelLast - 1)
            + " cat_span=" + (catLast - modelLast - 1) + " same_index=" + (model.stream().allMatch(p -> p.index().equals(model.get(0).index()))
            && categorizer.stream().allMatch(p -> p.index().equals(model.get(0).index()))));
    }

    public void verdict(JobExportConsistency.Verdict verdict) {
        log("verdict", "verdict=" + verdict);
    }

    public void pinViolated(String docId) {
        log("pin_violated", "doc=" + docId);
    }

    public void preflightDone(String outcome) {
        log("preflight_done", "outcome=" + outcome);
    }

    public void streamEnd(String outcome) {
        log("stream_end", "outcome=" + outcome);
    }

    private void log(String event, String detail) {
        logger.info("padj-probe job={} id={} event={} t_ms={} {}", jobId, requestId, event, (System.nanoTime() - startNanos) / 1_000_000, detail);
    }
}
