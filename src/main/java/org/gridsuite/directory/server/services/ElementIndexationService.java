/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.services;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.gridsuite.directory.server.NotificationService;
import org.gridsuite.directory.server.annotations.PostCompletion;
import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.IndexationAction;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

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
    public void addAll(@NonNull List<ElementIndexationInfos> elementsInfos) {
        if (elementsInfos.isEmpty()) {
            return;
        }
        publish(elementsInfos, IndexationAction.ADD);
    }

    @PostCompletion
    public void deleteAll(@NonNull List<UUID> elementUuids) {
        if (elementUuids.isEmpty()) {
            return;
        }
        List<ElementIndexationInfos> elementsInfos = elementUuids.stream().map(uuid -> ElementIndexationInfos.builder().id(uuid).build()).toList();
        publish(elementsInfos, IndexationAction.DELETE);
    }

    private void publish(List<ElementIndexationInfos> indexationInfos, IndexationAction action) {
        notificationService.emitElementsIndexation(indexationInfos, action);
    }
}
