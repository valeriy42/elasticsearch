/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.portable;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.core.Strings;
import org.elasticsearch.repositories.Repository;
import org.elasticsearch.repositories.blobstore.BlobStoreRepository;
import org.elasticsearch.xpack.core.security.SecurityContext;
import org.elasticsearch.xpack.core.security.action.user.HasPrivilegesAction;
import org.elasticsearch.xpack.core.security.action.user.HasPrivilegesRequest;
import org.elasticsearch.xpack.core.security.authz.RoleDescriptor;
import org.elasticsearch.xpack.core.security.support.Exceptions;

/**
 * SPIKE elastic-workspace-yvvn, evidence only. The three rules of the access layer that PR-14 names, each as a separate method so the
 * lines of each can be counted: the caller check, the path limit and the read-only check.
 */
public final class RepositoryAccess {

    public static final String ROOT = "ml-bundles";

    private RepositoryAccess() {}

    // ---- rule 1: the caller holds a privilege (a named cluster privilege or a cluster action) ----
    public static void checkCaller(Client client, SecurityContext securityContext, String[] privileges, ActionListener<Void> listener) {
        var request = new HasPrivilegesRequest();
        request.username(securityContext.getUser().principal());
        request.clusterPrivileges(privileges);
        request.indexPrivileges(new RoleDescriptor.IndicesPrivileges[0]);
        request.applicationPrivileges(new RoleDescriptor.ApplicationResourcePrivileges[0]);
        client.execute(HasPrivilegesAction.INSTANCE, request, listener.delegateFailureAndWrap((l, response) -> {
            if (response.isCompleteMatch() == false) {
                l.onFailure(
                    Exceptions.authorizationError(
                        "user [{}] lacks the cluster privileges {} that the repository bundle access requires",
                        request.username(),
                        String.join(",", privileges)
                    )
                );
            } else {
                l.onResponse(null);
            }
        }));
    }

    // ---- rule 2: the path stays under <base_path>/ml-bundles/ ----
    public static BlobPath limitedPath(Repository repository, String relative) {
        BlobPath path = ((BlobStoreRepository) repository).basePath();
        String[] segments = relative.split("/", -1);
        if (segments.length == 0 || ROOT.equals(segments[0]) == false) {
            throw new IllegalArgumentException(Strings.format("path [%s] must start with [%s/]", relative, ROOT));
        }
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.indexOf('\\') >= 0) {
                throw new IllegalArgumentException(Strings.format("path [%s] has an invalid segment [%s]", relative, segment));
            }
            path = path.add(segment);
        }
        return path;
    }

    // ---- rule 3: no write and no delete on a repository registered read-only ----
    public static void ensureWritable(Repository repository) {
        if (repository.isReadOnly()) {
            throw new IllegalArgumentException("repository [" + repository.getMetadata().name() + "] is read-only");
        }
    }
}
