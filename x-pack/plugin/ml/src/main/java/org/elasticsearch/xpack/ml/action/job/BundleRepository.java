/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.ml.action.job;

import org.elasticsearch.cluster.metadata.ProjectId;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.repositories.blobstore.BlobStoreRepository;

/** The blob store repository that holds the export. A repository of another type (a source repository) is rejected. */
final class BundleRepository {

    private BundleRepository() {}

    static BlobStoreRepository of(RepositoriesService repositoriesService, String name) {
        if (repositoriesService.repository(ProjectId.DEFAULT, name) instanceof BlobStoreRepository repository) {
            return repository;
        }
        throw new IllegalArgumentException("the repository [" + name + "] cannot hold an export");
    }
}
