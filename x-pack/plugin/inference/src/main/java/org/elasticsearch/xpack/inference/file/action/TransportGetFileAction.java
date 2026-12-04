/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.action;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.TransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.ParentTaskAssigningClient;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortBuilders;
import org.elasticsearch.search.sort.SortOrder;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Searches the {@code file_id} term and summarizes the hits, so a file reads back as one unit however many documents it produced. PoC.
 */
public class TransportGetFileAction extends TransportAction<GetFileAction.Request, GetFileAction.Response> {

    static final int MAX_DOCUMENTS = 10_000;
    private static final String[] SOURCE_FIELDS = new String[] {
        "resource_type",
        "embedded_path",
        "embedded_id_path",
        "parse_status",
        "warnings",
        "file" };

    private final Client client;
    private final ClusterService clusterService;

    @Inject
    public TransportGetFileAction(
        TransportService transportService,
        ActionFilters actionFilters,
        Client client,
        ClusterService clusterService
    ) {
        super(GetFileAction.NAME, actionFilters, transportService.getTaskManager(), EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.client = client;
        this.clusterService = clusterService;
    }

    @Override
    protected void doExecute(Task task, GetFileAction.Request request, ActionListener<GetFileAction.Response> listener) {
        SearchSourceBuilder source = new SearchSourceBuilder().size(MAX_DOCUMENTS)
            .query(QueryBuilders.termQuery("file_id", request.id()))
            .fetchSource(SOURCE_FIELDS, null)
            .sort(SortBuilders.fieldSort("depth").order(SortOrder.ASC).unmappedType("integer"))
            .sort(SortBuilders.fieldSort("embedded_id_path").order(SortOrder.ASC).missing("_first").unmappedType("keyword"));
        SearchRequest searchRequest = new SearchRequest(request.index()).source(source);
        new ParentTaskAssigningClient(client, clusterService.localNode(), task).search(
            searchRequest,
            // the search response is released by the caller once this returns, so copy everything out of the hits here
            listener.delegateFailureAndWrap((l, searchResponse) -> l.onResponse(toResponse(request.id(), searchResponse)))
        );
    }

    static GetFileAction.Response toResponse(String fileId, SearchResponse searchResponse) {
        SearchHit[] hits = searchResponse.getHits().getHits();
        if (hits.length == 0) {
            return GetFileAction.Response.notFound(fileId);
        }
        String status = "ok";
        List<String> warnings = new ArrayList<>();
        List<PutFileAction.Document> documents = new ArrayList<>(hits.length);
        Map<String, Object> file = null;
        for (SearchHit hit : hits) {
            Map<String, Object> s = hit.getSourceAsMap();
            Object parseStatus = s.get("parse_status");
            if ("partial".equals(parseStatus) || "failed".equals(parseStatus)) {
                status = (String) parseStatus;
            }
            Object w = s.get("warnings");
            if (w instanceof List<?> list) {
                for (Object o : list) {
                    warnings.add(String.valueOf(o));
                }
            } else if (w != null) {
                warnings.add(w.toString());
            }
            if (fileId.equals(hit.getId()) && s.get("file") instanceof Map<?, ?> f) {
                file = asStringMap(f);
            }
            Object type = s.get("resource_type");
            Object path = s.get("embedded_path");
            String typeString = type == null ? null : type.toString();
            documents.add(new PutFileAction.Document(hit.getId(), typeString, path == null ? "" : path.toString()));
        }
        return new GetFileAction.Response(fileId, true, status, file, documents, warnings);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }
}
