/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.action;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.TransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.ParentTaskAssigningClient;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.reindex.DeleteByQueryAction;
import org.elasticsearch.index.reindex.DeleteByQueryRequest;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;

/**
 * Delete-by-query on the {@code file_id} term with refresh, proceeding on version conflicts, so a file is removed as one unit. PoC.
 */
public class TransportDeleteFileAction extends TransportAction<DeleteFileAction.Request, DeleteFileAction.Response> {

    private final Client client;
    private final ClusterService clusterService;

    @Inject
    public TransportDeleteFileAction(
        TransportService transportService,
        ActionFilters actionFilters,
        Client client,
        ClusterService clusterService
    ) {
        super(DeleteFileAction.NAME, actionFilters, transportService.getTaskManager(), EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.client = client;
        this.clusterService = clusterService;
    }

    @Override
    protected void doExecute(Task task, DeleteFileAction.Request request, ActionListener<DeleteFileAction.Response> listener) {
        DeleteByQueryRequest dbq = new DeleteByQueryRequest(request.index()).setQuery(QueryBuilders.termQuery("file_id", request.id()))
            .setRefresh(true)
            .setAbortOnVersionConflict(false);
        new ParentTaskAssigningClient(client, clusterService.localNode(), task).execute(
            DeleteByQueryAction.INSTANCE,
            dbq,
            listener.delegateFailureAndWrap((l, r) -> l.onResponse(new DeleteFileAction.Response(request.id(), r.getDeleted())))
        );
    }
}
