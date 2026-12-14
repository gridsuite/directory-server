/**
 * Copyright (c) 2024, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import org.gridsuite.directory.server.dto.DirectoryElementStatus;
import org.gridsuite.directory.server.dto.ElementAttributes;
import org.gridsuite.directory.server.repository.DirectoryElementEntity;
import org.gridsuite.directory.server.repository.DirectoryElementRepository;
import org.gridsuite.directory.server.services.ElementIndexationService;
import org.gridsuite.directory.server.services.SupervisionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

/**
 * @author Kevin Le Saulnier <kevin.lesaulnier at rte-france.com>
 */
@SpringBootTest
class SupervisionTest {

    @Autowired
    SupervisionService supervisionService;

    @MockitoBean
    DirectoryElementRepository directoryElementRepository;

    @MockitoBean
    ElementIndexationService elementIndexationService;

    @Test
    void testDeleteElements() {
        List<UUID> uuidsToDelete = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        supervisionService.deleteElementsByIds(uuidsToDelete);

        verify(directoryElementRepository, times(1)).deleteAllById(uuidsToDelete);
        verify(elementIndexationService, times(1)).deleteElements(uuidsToDelete);
    }

    @Test
    void testGetElementsNotModifiedSince() {
        DirectoryElementEntity elementEntity = new DirectoryElementEntity(UUID.randomUUID(), null, "name", "STUDY", "userId", "description",
                Instant.now().minus(400, ChronoUnit.DAYS), Instant.now().minus(400, ChronoUnit.DAYS), "userId", List.of(), DirectoryElementStatus.CREATED);

        when(directoryElementRepository.findAllByTypeAndLastModificationDateBeforeOrderByLastModificationDateAsc(eq("STUDY"), any(Instant.class)))
                .thenReturn(List.of(elementEntity));

        List<ElementAttributes> result = supervisionService.getUnmodifiedElementsByType("STUDY", Duration.ofDays(365));

        assertEquals(1, result.size());
        verify(directoryElementRepository, times(1)).findAllByTypeAndLastModificationDateBeforeOrderByLastModificationDateAsc(eq("STUDY"), any(Instant.class));

        var invalidDuration = Duration.ofDays(-365);
        assertThrows(ResponseStatusException.class, () -> supervisionService.getUnmodifiedElementsByType("STUDY", invalidDuration));
    }

    @AfterEach
    public void verifyNoMoreInteractionsMocks() {
        verifyNoMoreInteractions(directoryElementRepository);
        verifyNoMoreInteractions(elementIndexationService);
    }
}
