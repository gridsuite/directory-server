/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.ElementsIndexationUpdate;
import org.gridsuite.directory.server.services.ElementIndexationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * @author Mathieu Deharbe <mathieu.deharbe at rte-france.com>
 */
class ElementIndexationServiceTest {

    // transaction manager without resource : only the transaction synchronizations are tested here
    private static final TransactionTemplate TRANSACTION_TEMPLATE = new TransactionTemplate(new AbstractPlatformTransactionManager() {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            // nothing to begin
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            // nothing to commit
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            // nothing to roll back
        }
    });

    private NotificationService notificationService;

    private ElementIndexationService elementIndexationService;

    @BeforeEach
    void setUp() {
        notificationService = mock(NotificationService.class);
        elementIndexationService = new ElementIndexationService(notificationService, 2);
    }

    @Test
    void testPublishedImmediatelyOutsideTransaction() {
        ElementIndexationInfos element = elementInfos(UUID.randomUUID(), "element");
        elementIndexationService.indexElements(List.of(element));
        verify(notificationService).emitElementsIndexation(new ElementsIndexationUpdate(List.of(element), List.of()));

        UUID deletedUuid = UUID.randomUUID();
        elementIndexationService.deleteElements(List.of(deletedUuid));
        verify(notificationService).emitElementsIndexation(new ElementsIndexationUpdate(List.of(), List.of(deletedUuid)));

        elementIndexationService.indexElements(List.of());
        elementIndexationService.deleteElements(List.of());
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testPublishedOnlyAfterCommitWithLastChangeOfEachElement() {
        UUID uuid1 = UUID.randomUUID();
        UUID uuid2 = UUID.randomUUID();
        UUID uuid3 = UUID.randomUUID();
        ElementIndexationInfos renamedElement1 = elementInfos(uuid1, "renamed1");
        ElementIndexationInfos reindexedElement3 = elementInfos(uuid3, "element3");

        TRANSACTION_TEMPLATE.executeWithoutResult(status -> {
            elementIndexationService.indexElements(List.of(elementInfos(uuid1, "element1"), elementInfos(uuid2, "element2")));
            elementIndexationService.indexElements(List.of(renamedElement1));
            elementIndexationService.deleteElements(List.of(uuid2, uuid3));
            elementIndexationService.indexElements(List.of(reindexedElement3));
            verifyNoInteractions(notificationService);
        });

        verify(notificationService).emitElementsIndexation(new ElementsIndexationUpdate(List.of(renamedElement1, reindexedElement3), List.of()));
        verify(notificationService).emitElementsIndexation(new ElementsIndexationUpdate(List.of(), List.of(uuid2)));
        verifyNoMoreInteractions(notificationService);

        // the pending changes are not kept for the next transaction
        ElementIndexationInfos element4 = elementInfos(UUID.randomUUID(), "element4");
        TRANSACTION_TEMPLATE.executeWithoutResult(status -> elementIndexationService.indexElements(List.of(element4)));
        verify(notificationService).emitElementsIndexation(new ElementsIndexationUpdate(List.of(element4), List.of()));
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testNothingPublishedOnRollback() {
        TRANSACTION_TEMPLATE.executeWithoutResult(status -> {
            elementIndexationService.indexElements(List.of(elementInfos(UUID.randomUUID(), "element")));
            elementIndexationService.deleteElements(List.of(UUID.randomUUID()));
            status.setRollbackOnly();
        });
        verifyNoInteractions(notificationService);
    }

    @Test
    void testMessagesArePartitioned() {
        List<ElementIndexationInfos> elements = List.of(
            elementInfos(UUID.randomUUID(), "e1"), elementInfos(UUID.randomUUID(), "e2"), elementInfos(UUID.randomUUID(), "e3"));
        List<UUID> deletedUuids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        TRANSACTION_TEMPLATE.executeWithoutResult(status -> {
            elementIndexationService.indexElements(elements);
            elementIndexationService.deleteElements(deletedUuids);
        });

        ArgumentCaptor<ElementsIndexationUpdate> captor = ArgumentCaptor.forClass(ElementsIndexationUpdate.class);
        verify(notificationService, times(4)).emitElementsIndexation(captor.capture());
        assertEquals(List.of(
            new ElementsIndexationUpdate(elements.subList(0, 2), List.of()),
            new ElementsIndexationUpdate(elements.subList(2, 3), List.of()),
            new ElementsIndexationUpdate(List.of(), deletedUuids.subList(0, 2)),
            new ElementsIndexationUpdate(List.of(), deletedUuids.subList(2, 3))
        ), captor.getAllValues());
    }

    @Test
    void testPublicationFailureDoesNotFailTheCommittedTransaction() {
        doThrow(new RuntimeException("broker unavailable")).when(notificationService).emitElementsIndexation(any());
        TRANSACTION_TEMPLATE.executeWithoutResult(status -> elementIndexationService.indexElements(List.of(elementInfos(UUID.randomUUID(), "element"))));
        verify(notificationService).emitElementsIndexation(any());
    }

    private static ElementIndexationInfos elementInfos(UUID uuid, String name) {
        UUID parentUuid = UUID.randomUUID();
        return new ElementIndexationInfos(uuid, name, parentUuid, "TYPE", "owner", Instant.now(), List.of(parentUuid), List.of("parent"));
    }
}
