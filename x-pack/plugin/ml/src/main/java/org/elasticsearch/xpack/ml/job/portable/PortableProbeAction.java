/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.ml.job.portable;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionRequestValidationException;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.ActionRunnable;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.action.UntypedActionRequest;
import org.elasticsearch.action.admin.cluster.repositories.get.GetRepositoriesAction;
import org.elasticsearch.action.admin.cluster.repositories.get.GetRepositoriesRequest;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.HandledTransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.cluster.metadata.ProjectId;
import org.elasticsearch.common.blobstore.BlobContainer;
import org.elasticsearch.common.blobstore.BlobPath;
import org.elasticsearch.common.blobstore.OperationPurpose;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.repositories.RepositoriesService;
import org.elasticsearch.repositories.Repository;
import org.elasticsearch.repositories.blobstore.BlobStoreRepository;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xpack.core.XPackSettings;
import org.elasticsearch.xpack.core.security.SecurityContext;
import org.elasticsearch.xpack.ml.MachineLearning;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.xpack.ml.MachineLearning.BASE_PATH;

/**
 * SPIKE elastic-workspace-yvvn, evidence only, never merged. One action that performs a single blob operation in a repository through
 * {@link RepositoryAccess}. Every rule can be switched off per request so that the unprotected behaviour can be measured.
 */
public final class PortableProbeAction extends ActionType<PortableProbeAction.Response> {

    public static final PortableProbeAction INSTANCE = new PortableProbeAction();
    public static final String NAME = "cluster:admin/xpack/ml/portable/probe";
    private static final OperationPurpose PURPOSE = OperationPurpose.SNAPSHOT_METADATA;

    private PortableProbeAction() {
        super(NAME);
    }

    public static final class Request extends UntypedActionRequest {
        final String repository;
        final String op;
        final String path;
        final String content;
        final String check; // none | has_privileges | get_repositories
        final String[] privileges;
        final boolean enforceReadOnly;
        final boolean limitPath;
        final int repeat;

        Request(
            String repository,
            String op,
            String path,
            String content,
            String check,
            String[] privileges,
            boolean enforceReadOnly,
            boolean limitPath,
            int repeat
        ) {
            this.repository = repository;
            this.op = op;
            this.path = path;
            this.content = content;
            this.check = check;
            this.privileges = privileges;
            this.enforceReadOnly = enforceReadOnly;
            this.limitPath = limitPath;
            this.repeat = repeat;
        }

        Request(StreamInput in) throws IOException {
            super(in);
            repository = in.readString();
            op = in.readString();
            path = in.readString();
            content = in.readString();
            check = in.readString();
            privileges = in.readStringArray();
            enforceReadOnly = in.readBoolean();
            limitPath = in.readBoolean();
            repeat = in.readVInt();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            super.writeTo(out);
            out.writeString(repository);
            out.writeString(op);
            out.writeString(path);
            out.writeString(content);
            out.writeString(check);
            out.writeStringArray(privileges);
            out.writeBoolean(enforceReadOnly);
            out.writeBoolean(limitPath);
            out.writeVInt(repeat);
        }

        @Override
        public ActionRequestValidationException validate() {
            return null;
        }
    }

    public static final class Response extends ActionResponse implements ToXContentObject {
        private final Map<String, Object> fields;

        Response(Map<String, Object> fields) {
            this.fields = fields;
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            out.writeGenericMap(fields);
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, ToXContent.Params params) throws IOException {
            return builder.map(fields);
        }
    }

    public static final class Transport extends HandledTransportAction<Request, Response> {
        private final ThreadPool threadPool;
        private final Client client;
        private final RepositoriesService repositoriesService;
        private final SecurityContext securityContext;
        private final boolean securityEnabled;

        @Inject
        public Transport(
            TransportService transportService,
            ActionFilters actionFilters,
            ThreadPool threadPool,
            Client client,
            RepositoriesService repositoriesService,
            Settings settings
        ) {
            super(NAME, transportService, actionFilters, Request::new, EsExecutors.DIRECT_EXECUTOR_SERVICE);
            this.threadPool = threadPool;
            this.client = client;
            this.repositoriesService = repositoriesService;
            this.securityEnabled = XPackSettings.SECURITY_ENABLED.get(settings);
            this.securityContext = securityEnabled ? new SecurityContext(settings, threadPool.getThreadContext()) : null;
        }

        @Override
        protected void doExecute(Task task, Request request, ActionListener<Response> listener) {
            Map<String, Object> out = new TreeMap<>();
            out.put("check", request.check);
            long start = System.nanoTime();
            ActionListener<Void> checked = listener.delegateFailureAndWrap((l, ignored) -> {
                out.put("check_nanos", System.nanoTime() - start);
                threadPool.executor(MachineLearning.UTILITY_THREAD_POOL_NAME).execute(ActionRunnable.supply(l, () -> {
                    operate(request, out);
                    return new Response(out);
                }));
            });
            switch (request.check) {
                case "none" -> checked.onResponse(null);
                case "has_privileges" -> RepositoryAccess.checkCaller(client, securityContext, request.privileges, checked);
                case "get_repositories" -> client.execute(
                    GetRepositoriesAction.INSTANCE,
                    new GetRepositoriesRequest(TimeValue.timeValueSeconds(30), new String[] { request.repository }),
                    checked.map(r -> null)
                );
                default -> listener.onFailure(new IllegalArgumentException("unknown check [" + request.check + "]"));
            }
        }

        private void operate(Request request, Map<String, Object> out) throws IOException {
            Repository repository = repositoriesService.repository(ProjectId.DEFAULT, request.repository);
            out.put("repository_type", repository.getMetadata().type());
            out.put("repository_read_only", repository.isReadOnly());
            boolean write = request.op.equals("write") || request.op.equals("delete") || request.op.equals("delete_blob");
            if (write && request.enforceReadOnly) {
                RepositoryAccess.ensureWritable(repository);
            }
            BlobPath full;
            if (request.limitPath) {
                full = RepositoryAccess.limitedPath(repository, request.path);
            } else {
                full = ((BlobStoreRepository) repository).basePath();
                for (String s : request.path.split("/")) {
                    full = full.add(s);
                }
            }
            out.put("resolved_path", full.buildAsString());
            var store = ((BlobStoreRepository) repository).blobStore();
            switch (request.op) {
                case "write" -> {
                    BlobPath dir = parent(full);
                    store.blobContainer(dir).writeBlob(PURPOSE, leaf(full), new BytesArray(request.content), false);
                    out.put("written", request.content.length());
                }
                case "read" -> {
                    try (InputStream in = store.blobContainer(parent(full)).readBlob(PURPOSE, leaf(full))) {
                        out.put("content", new String(in.readNBytes(200), java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
                case "delete_blob" -> {
                    store.blobContainer(parent(full)).deleteBlobsIgnoringIfNotExists(PURPOSE, List.of(leaf(full)).iterator());
                    out.put("deleted_blob", leaf(full));
                }
                case "delete" -> {
                    var result = store.blobContainer(full).delete(PURPOSE);
                    out.put("deleted_blobs", result.blobsDeleted());
                }
                case "list" -> {
                    BlobContainer c = store.blobContainer(full);
                    out.put("blobs", List.copyOf(c.listBlobs(PURPOSE).keySet()));
                    out.put("children", List.copyOf(c.children(PURPOSE).keySet()));
                }
                default -> throw new IllegalArgumentException("unknown op [" + request.op + "]");
            }
        }

        private static BlobPath parent(BlobPath p) {
            return p.parent();
        }

        private static String leaf(BlobPath p) {
            List<String> parts = p.parts();
            return parts.get(parts.size() - 1);
        }
    }

    public static final class Rest extends BaseRestHandler {
        @Override
        public List<Route> routes() {
            return List.of(new Route(POST, BASE_PATH + "_portable_probe/{repository}"));
        }

        @Override
        public String getName() {
            return "ml_portable_probe_action";
        }

        @Override
        protected RestChannelConsumer prepareRequest(RestRequest r, NodeClient client) {
            var request = new Request(
                r.param("repository"),
                r.param("op", "list"),
                r.param("path", "ml-bundles"),
                r.param("content", ""),
                r.param("check", "none"),
                r.paramAsStringArray("priv", new String[] { "cluster:admin/repository/get" }),
                r.paramAsBoolean("enforce_read_only", true),
                r.paramAsBoolean("limit_path", true),
                r.paramAsInt("repeat", 1)
            );
            return channel -> client.execute(INSTANCE, request, new RestToXContentListener<>(channel));
        }
    }
}
