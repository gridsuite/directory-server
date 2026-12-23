/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.services;

import lombok.extern.slf4j.Slf4j;
import org.gridsuite.directory.server.NotificationService;
import org.gridsuite.directory.server.annotations.PostCompletion;
import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.ElementsIndexationUpdate;
import org.springframework.stereotype.Service;

import java.util.*;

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

    private final NotificationService notificationService;

    public ElementIndexationService(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @PostCompletion
    public void indexElements(Collection<ElementIndexationInfos> elementsInfos) {
        if (!elementsInfos.isEmpty()) {
            publish(new ElementsIndexationUpdate(List.copyOf(elementsInfos), List.of()));
        }
    }

    @PostCompletion
    public void deleteElements(Collection<UUID> elementsUuids) {
        if (!elementsUuids.isEmpty()) {
            publish(new ElementsIndexationUpdate(List.of(), List.copyOf(elementsUuids)));
        }
    }

    private void publish(ElementsIndexationUpdate update) {
        try {
            notificationService.emitElementsIndexation(update);
        } catch (Exception e) {
            log.error("Failed to publish the indexation of {} elements and the deletion of {} elements",
                    update.elementsToIndex().size(), update.elementsUuidsToDelete().size(), e);
        }
    }
}
