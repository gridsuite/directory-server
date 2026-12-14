/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.services;

import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.gridsuite.directory.server.NotificationService;
import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.ElementsIndexationUpdate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.*;
import java.util.function.Consumer;

/**
 * Publishes the directory elements changes that must be reflected in the elements index (owned by explore-server).
 * <p>
 * When called inside a transaction, the changes are accumulated and only published once the transaction is committed,
 * so that a rolled back change is never indexed. Outside of a transaction, the changes are published immediately.
 *
 * @author Mathieu Deharbe <mathieu.deharbe at rte-france.com>
 */
@Slf4j
@Service
public class ElementIndexationService {

    // key of the changes pending in the current transaction
    // TODO : voir si ce système est bon et lisible ou si le @PostCompletion  de study-server en annotation faisait aussi bien le boulot
    private static final Object PENDING_INDEXATION_KEY = new Object();

    private final NotificationService notificationService;

    private final int partitionSize;

    public ElementIndexationService(NotificationService notificationService,
                                    @Value("${directory.indexation.partition-size:1000}") int partitionSize) {
        this.notificationService = notificationService;
        this.partitionSize = partitionSize;
    }

    public void indexElements(Collection<ElementIndexationInfos> elementsInfos) {
        if (!elementsInfos.isEmpty()) {
            publish(pending -> elementsInfos.forEach(pending::index));
        }
    }

    public void deleteElements(Collection<UUID> elementsUuids) {
        if (!elementsUuids.isEmpty()) {
            publish(pending -> elementsUuids.forEach(pending::delete));
        }
    }

    private void publish(Consumer<PendingIndexation> change) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            // no transaction is occuring the change is sent immediately
            PendingIndexation pending = new PendingIndexation();
            change.accept(pending);
            send(pending);
            return;
        }
        PendingIndexation pending = (PendingIndexation) TransactionSynchronizationManager.getResource(PENDING_INDEXATION_KEY);
        if (pending == null) {
            pending = new PendingIndexation();
            TransactionSynchronizationManager.bindResource(PENDING_INDEXATION_KEY, pending);
            TransactionSynchronizationManager.registerSynchronization(new PendingIndexationSynchronization(pending));
        }
        change.accept(pending);
    }

    private void send(PendingIndexation pending) {
        try {
            Lists.partition(List.copyOf(pending.elementsToIndex.values()), partitionSize)
                    .forEach(elements -> notificationService.emitElementsIndexation(new ElementsIndexationUpdate(elements, List.of())));
            Lists.partition(List.copyOf(pending.elementsUuidsToDelete), partitionSize)
                    .forEach(uuids -> notificationService.emitElementsIndexation(new ElementsIndexationUpdate(List.of(), uuids)));
        } catch (Exception e) {
            // the directory changes are already committed : we don't fail the request, the index can be fixed by a reindexation
            log.error("Failed to publish the indexation of {} elements and the deletion of {} elements",
                    pending.elementsToIndex.size(), pending.elementsUuidsToDelete.size(), e);
        }
    }

    /**
     * Changes of one transaction. The last change of an element wins : an element is never both indexed and deleted.
     */
    private static final class PendingIndexation {
        private final Map<UUID, ElementIndexationInfos> elementsToIndex = new LinkedHashMap<>();
        private final Set<UUID> elementsUuidsToDelete = new LinkedHashSet<>();

        private void index(ElementIndexationInfos elementInfos) {
            elementsUuidsToDelete.remove(elementInfos.id());
            elementsToIndex.put(elementInfos.id(), elementInfos);
        }

        private void delete(UUID elementUuid) {
            elementsToIndex.remove(elementUuid);
            elementsUuidsToDelete.add(elementUuid);
        }
    }

    private final class PendingIndexationSynchronization implements TransactionSynchronization {
        private final PendingIndexation pending;

        private PendingIndexationSynchronization(PendingIndexation pending) {
            this.pending = pending;
        }

        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResource(PENDING_INDEXATION_KEY);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(PENDING_INDEXATION_KEY, pending);
        }

        @Override
        public void afterCommit() {
            send(pending);
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(PENDING_INDEXATION_KEY);
        }
    }
}
