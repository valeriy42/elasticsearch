/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.job.imports;

import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Measurement only (spike znvs): total time and call count of every call the importer makes on the target. Not for production. */
public final class ImportTiming {

    private static final Map<String, LongAdder[]> TOTALS = new ConcurrentHashMap<>();

    private ImportTiming() {}

    public static JobImporter.Target wrap(JobImporter.Target target) {
        return (JobImporter.Target) Proxy.newProxyInstance(JobImporter.Target.class.getClassLoader(), new Class<?>[] { JobImporter.Target.class }, (p, m, args) -> {
            long start = System.nanoTime();
            try {
                return m.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            } finally {
                LongAdder[] t = TOTALS.computeIfAbsent(m.getName(), k -> new LongAdder[] { new LongAdder(), new LongAdder() });
                t[0].increment();
                t[1].add(System.nanoTime() - start);
            }
        });
    }

    public static void logAndReset() {
        Map<String, String> out = new TreeMap<>();
        TOTALS.forEach((k, v) -> out.put(k, v[0].sum() + " calls " + (v[1].sum() / 1_000_000) + " ms"));
        TOTALS.clear();
        LogManager.getLogger(ImportTiming.class).info("import target timing {}", out);
    }
}
