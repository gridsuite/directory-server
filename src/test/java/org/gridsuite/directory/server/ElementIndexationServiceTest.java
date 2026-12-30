/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import org.gridsuite.directory.server.annotations.PostCompletionAdapter;
import org.gridsuite.directory.server.annotations.PostCompletionAnnotationAspect;
import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.IndexationAction;
import org.gridsuite.directory.server.services.ElementIndexationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
        // without Spring context, the aspect handling @PostCompletion has to be applied explicitly
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(new ElementIndexationService(notificationService));
        proxyFactory.addAspect(new PostCompletionAnnotationAspect(new PostCompletionAdapter()));
        elementIndexationService = proxyFactory.getProxy();
    }

    @Test
    void testPublishedImmediatelyOutsideTransaction() {
        ElementIndexationInfos element = createIndexationInfos(UUID.randomUUID(), "element");
        elementIndexationService.addAll(List.of(element));
        verify(notificationService).emitElementsIndexation(List.of(element), IndexationAction.ADD);

        UUID deletedUuid = UUID.randomUUID();
        elementIndexationService.deleteAll(List.of(deletedUuid));
        verify(notificationService).emitElementsIndexation(List.of(createIndexationInfosToDelete(deletedUuid)), IndexationAction.DELETE);

        elementIndexationService.addAll(List.of());
        elementIndexationService.deleteAll(List.of());
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testPublishedOnlyAfterCommitInCallOrder() {
        UUID uuid1 = UUID.randomUUID();
        UUID uuid2 = UUID.randomUUID();
        UUID uuid3 = UUID.randomUUID();
        ElementIndexationInfos element1 = createIndexationInfos(uuid1, "element1");
        ElementIndexationInfos element2 = createIndexationInfos(uuid2, "element2");
        ElementIndexationInfos renamedElement1 = createIndexationInfos(uuid1, "renamed1");
        ElementIndexationInfos reindexedElement3 = createIndexationInfos(uuid3, "element3");

        TRANSACTION_TEMPLATE.executeWithoutResult(status -> {
            elementIndexationService.addAll(List.of(element1, element2));
            elementIndexationService.addAll(List.of(renamedElement1));
            elementIndexationService.deleteAll(List.of(uuid2, uuid3));
            elementIndexationService.addAll(List.of(reindexedElement3));
            verifyNoInteractions(notificationService);
        });

        InOrder inOrder = inOrder(notificationService);
        inOrder.verify(notificationService).emitElementsIndexation(List.of(element1, element2), IndexationAction.ADD);
        inOrder.verify(notificationService).emitElementsIndexation(List.of(renamedElement1), IndexationAction.ADD);
        inOrder.verify(notificationService).emitElementsIndexation(List.of(createIndexationInfosToDelete(uuid2), createIndexationInfosToDelete(uuid3)), IndexationAction.DELETE);
        inOrder.verify(notificationService).emitElementsIndexation(List.of(reindexedElement3), IndexationAction.ADD);
        verifyNoMoreInteractions(notificationService);

        // the pending changes are not kept for the next transaction
        ElementIndexationInfos element4 = createIndexationInfos(UUID.randomUUID(), "element4");
        TRANSACTION_TEMPLATE.executeWithoutResult(status -> elementIndexationService.addAll(List.of(element4)));
        verify(notificationService).emitElementsIndexation(List.of(element4), IndexationAction.ADD);
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testPublicationFailureDoesNotFailTheCommittedTransaction() {
        doThrow(new RuntimeException("broker unavailable")).when(notificationService).emitElementsIndexation(any(), any());
        TRANSACTION_TEMPLATE.executeWithoutResult(status -> elementIndexationService.addAll(List.of(createIndexationInfos(UUID.randomUUID(), "element"))));
        verify(notificationService).emitElementsIndexation(any(), any());
    }

    private static ElementIndexationInfos createIndexationInfos(UUID uuid, String name) {
        UUID parentUuid = UUID.randomUUID();
        return new ElementIndexationInfos(uuid, name, parentUuid, "TYPE", "owner", Instant.now(), List.of(parentUuid), List.of("parent"));
    }

    private static ElementIndexationInfos createIndexationInfosToDelete(UUID uuid) {
        return ElementIndexationInfos.builder().id(uuid).build();
    }
}
