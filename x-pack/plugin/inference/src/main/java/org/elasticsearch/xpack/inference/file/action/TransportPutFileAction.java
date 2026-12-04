/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.action;

import org.elasticsearch.ExceptionsHelper;
import org.elasticsearch.ResourceAlreadyExistsException;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.admin.indices.create.CreateIndexRequest;
import org.elasticsearch.action.admin.indices.mapping.get.GetMappingsRequest;
import org.elasticsearch.action.admin.indices.mapping.get.GetMappingsResponse;
import org.elasticsearch.action.admin.indices.mapping.put.PutMappingRequest;
import org.elasticsearch.action.bulk.BulkItemResponse;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.TransportAction;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.ParentTaskAssigningClient;
import org.elasticsearch.cluster.metadata.MappingMetadata;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.UUIDs;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.index.IndexNotFoundException;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.reindex.DeleteByQueryAction;
import org.elasticsearch.index.reindex.DeleteByQueryRequest;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;
import org.elasticsearch.xpack.inference.file.AttachmentStrategy;
import org.elasticsearch.xpack.inference.file.DocumentExtractionClient;
import org.elasticsearch.xpack.inference.file.ExtractionResult;
import org.elasticsearch.xpack.inference.file.FileDocumentBuilder;
import org.elasticsearch.xpack.inference.file.FileDocumentBuilder.BuiltDocument;
import org.elasticsearch.xpack.inference.file.FileMappings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Coordinating-node orchestration of a file put: ensure the index, extract, build and bulk-index documents, sweep stale ones. PoC.
 * <p>
 * The steps are not transactional: a file is several documents, and a failure or a concurrent put between the bulk and the sweep
 * leaves a mix of generations. Request-level problems are reported in the response body with a matching REST status; the listener
 * only fails on unexpected errors.
 */
public class TransportPutFileAction extends TransportAction<PutFileAction.Request, PutFileAction.Response> {

    private static final TimeValue MASTER_TIMEOUT = TimeValue.timeValueSeconds(30);
    private static final String ATTACHMENTS_META = "attachments";

    private final Client client;
    private final ClusterService clusterService;
    private final DocumentExtractionClient extractionClient;
    private final String inferenceId;

    @Inject
    public TransportPutFileAction(
        TransportService transportService,
        ActionFilters actionFilters,
        Client client,
        ClusterService clusterService,
        DocumentExtractionClient extractionClient
    ) {
        super(PutFileAction.NAME, actionFilters, transportService.getTaskManager(), EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.client = client;
        this.clusterService = clusterService;
        this.extractionClient = extractionClient;
        this.inferenceId = FileMappings.INFERENCE_ID_SETTING.get(clusterService.getSettings());
    }

    /**
     * What {@link #ensureIndex} settled on.
     *
     * @param semanticInferenceId {@code inference_id} of the index's {@code semantic_text} {@code content}; null if {@code content}
     *                            is mapped as something else, and then no chunks or vectors are written
     */
    private record IndexState(AttachmentStrategy strategy, Set<String> omitFields, @Nullable String semanticInferenceId) {}

    @Override
    protected void doExecute(Task task, PutFileAction.Request request, ActionListener<PutFileAction.Response> listener) {
        String fileId = request.id() != null ? request.id() : UUIDs.base64UUID();
        PutFileAction.Response response = new PutFileAction.Response(fileId);
        Client taskClient = new ParentTaskAssigningClient(client, clusterService.localNode(), task);

        Set<String> collide = new TreeSet<>(request.fields().keySet());
        collide.retainAll(FileMappings.coreProperties(inferenceId).keySet());
        if (collide.isEmpty() == false) {
            response.addWarning("caller fields " + collide + " collide with core fields; core values win");
        }

        ensureIndex(taskClient, request, response, true, listener.delegateFailureAndWrap((l, state) -> {
            extractionClient.extract(
                request.source(),
                l.delegateFailureAndWrap((l2, ext) -> index(taskClient, request, response, state, ext, l2))
            );
        }));
    }

    private void ensureIndex(
        Client taskClient,
        PutFileAction.Request request,
        PutFileAction.Response response,
        boolean mayCreate,
        ActionListener<IndexState> listener
    ) {
        String index = request.index();
        taskClient.admin().indices().getMappings(new GetMappingsRequest(MASTER_TIMEOUT).indices(index), ActionListener.wrap(r -> {
            reconcileMapping(taskClient, request, response, r, listener);
        }, e -> {
            if (mayCreate == false || ExceptionsHelper.unwrapCause(e) instanceof IndexNotFoundException == false) {
                listener.onFailure(e);
                return;
            }
            AttachmentStrategy strategy = request.attachments() != null ? request.attachments() : AttachmentStrategy.SEPARATE;
            Map<String, Object> mapping = new HashMap<>();
            mapping.put("_meta", Map.of(FileMappings.META_KEY, Map.of(ATTACHMENTS_META, strategy.toString())));
            mapping.put("properties", FileMappings.coreProperties(inferenceId));
            taskClient.admin()
                .indices()
                .create(
                    new CreateIndexRequest(index).mapping(mapping),
                    ActionListener.wrap(created -> listener.onResponse(new IndexState(strategy, Set.of(), inferenceId)), ce -> {
                        if (ExceptionsHelper.unwrapCause(ce) instanceof ResourceAlreadyExistsException) {
                            // lost a creation race: adopt whatever the winner created
                            ensureIndex(taskClient, request, response, false, listener);
                        } else {
                            listener.onFailure(ce);
                        }
                    })
                );
        }));
    }

    @SuppressWarnings("unchecked")
    private void reconcileMapping(
        Client taskClient,
        PutFileAction.Request request,
        PutFileAction.Response response,
        GetMappingsResponse mappings,
        ActionListener<IndexState> listener
    ) {
        if (mappings.mappings().size() != 1) {
            listener.onFailure(new IllegalArgumentException("[" + request.index() + "] must resolve to exactly one index"));
            return;
        }
        Map.Entry<String, MappingMetadata> entry = mappings.mappings().entrySet().iterator().next();
        String concreteIndex = entry.getKey();
        Map<String, Object> mapping = entry.getValue() == null ? Map.of() : entry.getValue().sourceAsMap();
        Map<String, Object> meta = mapping.get("_meta") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> docAiMeta = meta.get(FileMappings.META_KEY) instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        AttachmentStrategy stored = docAiMeta.get(ATTACHMENTS_META) instanceof String s ? AttachmentStrategy.fromString(s) : null;
        AttachmentStrategy requested = request.attachments();
        if (stored != null && requested != null && requested != stored) {
            response.addWarning("index [" + request.index() + "] uses attachments=" + stored + "; requested " + requested + " ignored");
        }
        AttachmentStrategy strategy = stored != null ? stored : requested != null ? requested : AttachmentStrategy.SEPARATE;

        Map<String, Object> have = mapping.get("properties") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        FileMappings.MappingDiff diff = FileMappings.diff(FileMappings.coreProperties(inferenceId), have);
        String semanticInferenceId = semanticInferenceId(have, response);
        Set<String> omit = new HashSet<>();
        for (FileMappings.Conflict c : diff.conflicts()) {
            // string-typed user mappings still accept our (string) values; anything else gets omitted
            boolean dropped = FileMappings.STRINGY.contains(c.have()) == false;
            if (dropped) {
                omit.add(c.field());
            }
            response.addWarning(
                "core field ["
                    + c.field()
                    + "] is mapped as ["
                    + c.have()
                    + "], expected ["
                    + c.want()
                    + "]"
                    + (dropped ? "; value omitted" : "")
            );
        }

        Map<String, Object> update = new HashMap<>();
        if (diff.missing().isEmpty() == false) {
            update.put("properties", diff.missing());
        }
        if (stored == null) {
            // put-mapping replaces _meta wholesale: merge with the user's
            Map<String, Object> newDocAi = new HashMap<>(docAiMeta);
            newDocAi.put(ATTACHMENTS_META, strategy.toString());
            Map<String, Object> newMeta = new HashMap<>(meta);
            newMeta.put(FileMappings.META_KEY, newDocAi);
            update.put("_meta", newMeta);
        }
        IndexState state = new IndexState(strategy, omit, semanticInferenceId);
        if (update.isEmpty()) {
            listener.onResponse(state);
            return;
        }
        taskClient.admin()
            .indices()
            .putMapping(new PutMappingRequest(concreteIndex).source(update), ActionListener.wrap(ack -> listener.onResponse(state), e -> {
                response.addWarning("could not add core fields: " + e.getMessage());
                listener.onResponse(state);
            }));
    }

    /**
     * The {@code inference_id} to write {@code _inference_fields} with: the existing {@code semantic_text} field's, or the node
     * setting's when {@code content} is missing (it is added with the default mapping). Null, with a warning, when {@code content}
     * is mapped as another type: a user-created text field cannot take chunks, so only the text is indexed.
     */
    @SuppressWarnings("unchecked")
    @Nullable
    private String semanticInferenceId(Map<String, Object> have, PutFileAction.Response response) {
        if (have.get(FileMappings.CONTENT_FIELD) instanceof Map<?, ?> == false) {
            return inferenceId;
        }
        Map<String, Object> content = (Map<String, Object>) have.get(FileMappings.CONTENT_FIELD);
        if ("semantic_text".equals(content.get("type")) == false) {
            response.addWarning(
                "["
                    + FileMappings.CONTENT_FIELD
                    + "] is mapped as ["
                    + content.getOrDefault("type", "object")
                    + "], not [semantic_text]: chunks, locators and vectors are not stored"
            );
            return null;
        }
        Map<String, Object> subFields = content.get("fields") instanceof Map<?, ?> f ? (Map<String, Object>) f : Map.of();
        if (subFields.containsKey(FileMappings.CONTENT_TEXT_SUBFIELD) == false) {
            response.addWarning(
                "["
                    + FileMappings.CONTENT_FIELD
                    + "] has no ["
                    + FileMappings.CONTENT_TEXT_SUBFIELD
                    + "] multi-field: no lexical index of the content"
            );
        }
        return content.get("inference_id") instanceof String id ? id : inferenceId;
    }

    private void index(
        Client taskClient,
        PutFileAction.Request request,
        PutFileAction.Response response,
        IndexState state,
        ExtractionResult ext,
        ActionListener<PutFileAction.Response> listener
    ) {
        for (Map<String, Object> w : ext.warnings()) {
            Object idPath = w.get("id_path");
            String where = idPath == null || idPath.toString().isEmpty() ? "/" : idPath.toString();
            String value = String.valueOf(w.get("value"));
            response.addWarning(where + " " + w.get("key") + ": " + (value.length() > 200 ? value.substring(0, 200) : value));
        }
        if (ext.isFailed()) {
            fail(response, RestStatus.UNPROCESSABLE_ENTITY, ext.error() != null ? ext.error() : "no documents extracted", listener);
            return;
        }
        List<BuiltDocument> docs = FileDocumentBuilder.build(
            response.id(),
            ext,
            request.source(),
            state.strategy(),
            request.fields(),
            state.omitFields(),
            state.semanticInferenceId()
        );
        for (BuiltDocument d : docs) {
            for (String w : d.warnings()) {
                response.addWarning("document [" + d.id() + "] " + w);
            }
        }
        if (docs.isEmpty()) {
            fail(response, RestStatus.UNPROCESSABLE_ENTITY, "no container document extracted", listener);
            return;
        }
        BulkRequest bulk = new BulkRequest().setRefreshPolicy(WriteRequest.RefreshPolicy.WAIT_UNTIL);
        for (BuiltDocument d : docs) {
            bulk.add(new IndexRequest(request.index()).id(d.id()).source(d.source()));
        }
        taskClient.bulk(bulk, ActionListener.wrap(br -> {
            List<String> indexedIds = new ArrayList<>();
            BulkItemResponse[] items = br.getItems();
            for (int i = 0; i < items.length; i++) {
                BuiltDocument d = docs.get(i);
                if (items[i].isFailed()) {
                    response.addWarning("document [" + d.id() + "] not indexed: " + items[i].getFailureMessage());
                } else {
                    indexedIds.add(d.id());
                    response.addDocument(new PutFileAction.Document(d.id(), d.type(), d.path()));
                }
            }
            sweep(taskClient, request, response, indexedIds, docs.size(), ext, listener);
        }, e -> fail(response, RestStatus.BAD_GATEWAY, "bulk failed: " + e.getMessage(), listener)));
    }

    /** Deletes documents previously derived from this file id that were not just (re)written. */
    private void sweep(
        Client taskClient,
        PutFileAction.Request request,
        PutFileAction.Response response,
        List<String> indexedIds,
        int attempted,
        ExtractionResult ext,
        ActionListener<PutFileAction.Response> listener
    ) {
        DeleteByQueryRequest dbq = new DeleteByQueryRequest(request.index()).setQuery(
            QueryBuilders.boolQuery()
                .filter(QueryBuilders.termQuery("file_id", response.id()))
                .mustNot(QueryBuilders.idsQuery().addIds(indexedIds.toArray(String[]::new)))
        ).setRefresh(true).setAbortOnVersionConflict(false);
        taskClient.execute(DeleteByQueryAction.INSTANCE, dbq, ActionListener.wrap(r -> {
            if (r.getDeleted() > 0) {
                response.replacedStale(r.getDeleted());
            }
            finish(response, indexedIds.size(), attempted, ext, listener);
        }, e -> {
            response.addWarning("stale-document sweep failed: " + e.getMessage());
            finish(response, indexedIds.size(), attempted, ext, listener);
        }));
    }

    private static void finish(
        PutFileAction.Response response,
        int indexed,
        int attempted,
        ExtractionResult ext,
        ActionListener<PutFileAction.Response> listener
    ) {
        if (indexed == 0) {
            fail(response, RestStatus.INTERNAL_SERVER_ERROR, null, listener);
            return;
        }
        boolean partial = indexed < attempted || "partial".equals(ext.status());
        response.status(partial ? PutFileAction.Status.PARTIAL : PutFileAction.Status.OK).restStatus(RestStatus.OK);
        listener.onResponse(response);
    }

    private static void fail(
        PutFileAction.Response response,
        RestStatus status,
        @Nullable String error,
        ActionListener<PutFileAction.Response> listener
    ) {
        response.status(PutFileAction.Status.FAILED).restStatus(status);
        if (error != null) {
            response.error(error);
        }
        listener.onResponse(response);
    }
}
