/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.action;

import org.elasticsearch.ExceptionsHelper;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.ActionFilters;
import org.elasticsearch.action.support.TransportAction;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.client.internal.ParentTaskAssigningClient;
import org.elasticsearch.cluster.service.ClusterService;
import org.elasticsearch.common.util.concurrent.EsExecutors;
import org.elasticsearch.common.util.concurrent.ThrottledIterator;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.injection.guice.Inject;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.transport.TransportService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.IntStream;

/**
 * Runs {@link PutFileAction} for each bulk item, one at a time, as child tasks of the bulk task, and collects per-item results. A failed
 * item (unparseable, or the put failed) never fails the whole request. PoC.
 */
public class TransportBulkFileAction extends TransportAction<BulkFileAction.Request, BulkFileAction.Response> {

    private final Client client;
    private final ClusterService clusterService;

    @Inject
    public TransportBulkFileAction(
        TransportService transportService,
        ActionFilters actionFilters,
        Client client,
        ClusterService clusterService
    ) {
        super(BulkFileAction.NAME, actionFilters, transportService.getTaskManager(), EsExecutors.DIRECT_EXECUTOR_SERVICE);
        this.client = client;
        this.clusterService = clusterService;
    }

    @Override
    protected void doExecute(Task task, BulkFileAction.Request request, ActionListener<BulkFileAction.Response> listener) {
        List<BulkFileAction.Item> items = request.items();
        AtomicReferenceArray<PutFileAction.Response> results = new AtomicReferenceArray<>(items.size());
        Client childClient = new ParentTaskAssigningClient(client, clusterService.localNode(), task);
        ThrottledIterator.run(
            IntStream.range(0, items.size()).iterator(),
            (releasable, i) -> runItem(childClient, items.get(i), i, results, releasable),
            1,
            () -> {
                List<BulkFileAction.ItemResult> out = new ArrayList<>(items.size());
                for (int i = 0; i < items.size(); i++) {
                    out.add(new BulkFileAction.ItemResult(items.get(i).op(), results.get(i)));
                }
                listener.onResponse(new BulkFileAction.Response(out));
            }
        );
    }

    private static void runItem(
        Client childClient,
        BulkFileAction.Item item,
        int slot,
        AtomicReferenceArray<PutFileAction.Response> results,
        Releasable releasable
    ) {
        if (item.failure() != null) {
            results.set(slot, item.failure());
            releasable.close();
            return;
        }
        PutFileAction.Request put = item.request();
        try {
            childClient.execute(PutFileAction.INSTANCE, put, ActionListener.releaseAfter(new ActionListener<PutFileAction.Response>() {
                @Override
                public void onResponse(PutFileAction.Response response) {
                    results.set(slot, response);
                }

                @Override
                public void onFailure(Exception e) {
                    results.set(slot, failure(put, e));
                }
            }, releasable));
        } catch (Exception e) {
            // execute should report failures to the listener; guard anyway since ThrottledIterator forbids throwing
            results.set(slot, failure(put, e));
            releasable.close();
        }
    }

    private static PutFileAction.Response failure(PutFileAction.Request put, Exception e) {
        return PutFileAction.Response.failed(put.id(), ExceptionsHelper.status(e), e.getMessage());
    }
}
