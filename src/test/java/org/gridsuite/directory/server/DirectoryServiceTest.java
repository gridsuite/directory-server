/**
 * Copyright (c) 2024 RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import org.gridsuite.directory.server.dto.DirectoryInfos;
import org.gridsuite.directory.server.dto.ElementAttributes;
import org.gridsuite.directory.server.dto.RootDirectoryAttributes;
import org.gridsuite.directory.server.elasticsearch.DirectoryElementInfosRepository;
import org.gridsuite.directory.server.error.DirectoryBusinessErrorCode;
import org.gridsuite.directory.server.error.DirectoryException;
import org.gridsuite.directory.server.repository.DirectoryElementEntity;
import org.gridsuite.directory.server.repository.DirectoryElementRepository;
import org.gridsuite.directory.server.services.DirectoryRepositoryService;
import org.gridsuite.directory.server.services.PermissionService;
import org.gridsuite.directory.server.utils.DirectoryTestUtils;
import org.gridsuite.directory.server.utils.elasticsearch.DisableElasticsearch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static org.gridsuite.directory.server.DirectoryService.DIRECTORY;
import static org.gridsuite.directory.server.DirectoryService.MAX_RETRY;
import static org.gridsuite.directory.server.dto.DirectoryElementStatus.CREATED;
import static org.gridsuite.directory.server.error.DirectoryBusinessErrorCode.*;
import static org.gridsuite.directory.server.utils.DirectoryTestUtils.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@DisableElasticsearch
class DirectoryServiceTest {
    public static final String TYPE_01 = "TYPE_01";
    public static final String TYPE_02 = "TYPE_02";

    private static final UUID ELEMENT_ID_1 = UUID.randomUUID();
    private static final UUID ELEMENT_ID_2 = UUID.randomUUID();

    private static final String ELEMENT_NAME_1 = "element1";
    private static final String ELEMENT_NAME_2 = "element2";

    @MockitoSpyBean
    DirectoryService directoryService;

    @MockitoSpyBean
    DirectoryElementRepository directoryElementRepository;

    @MockitoSpyBean
    DirectoryRepositoryService directoryRepositoryService;

    @MockitoBean
    DirectoryElementInfosRepository directoryElementInfosRepository;

    @MockitoBean
    NotificationService notificationService;

    @MockitoBean
    PermissionService permissionService;

    @BeforeEach
    public void setup() {
        directoryElementRepository.deleteAll();
    }

    @Test
    void testDeleteMultipleElementsFromOneDirectory() {
        DirectoryElementEntity parentDirectory = createRootElement("root", DIRECTORY, "user1");
        UUID parentDirectoryUuid = parentDirectory.getId();

        DirectoryElementEntity dir1 = createElement(parentDirectoryUuid, "dir1", DIRECTORY, "user1");
        DirectoryElementEntity element0 = createElement(parentDirectoryUuid, "elementName0", TYPE_02, "user1");
        DirectoryElementEntity element1 = createElement(parentDirectoryUuid, "elementName1", TYPE_01, "user1");
        DirectoryElementEntity element2 = createElement(parentDirectoryUuid, "elementName2", TYPE_01, "user1");
        DirectoryElementEntity elementFromOtherDir = createElement(UUID.randomUUID(), "elementName3", TYPE_01, "user1");

        List<DirectoryElementEntity> elementsToDelete = List.of(
                dir1,
                element0,
                element1,
                element2,
                elementFromOtherDir
        );

        List<UUID> elementToDeleteUuids = elementsToDelete.stream().map(DirectoryElementEntity::getId).toList();
        // following elements should not be deleted with this call
        // - elements with type DIRECTORY
        // - elements having a parent directory different from the one passed as parameter

        List<DirectoryElementEntity> elementsExpectedToDelete = elementsToDelete.stream()
                .filter(e -> !DIRECTORY.equals(e.getType()))
                .filter(e -> e.getParentId().equals(parentDirectoryUuid))
                .toList();

        List<UUID> elementExpectedToDeleteUuids = elementsExpectedToDelete.stream().map(DirectoryElementEntity::getId).toList();

        when(directoryElementRepository.findById(parentDirectoryUuid)).thenReturn(Optional.of(parentDirectory));
        when(directoryElementRepository.findAllByIdIn(elementToDeleteUuids)).thenReturn(elementsToDelete);
        when(directoryElementRepository.findAllByIdInAndParentIdAndTypeNot(elementToDeleteUuids, parentDirectoryUuid, DIRECTORY))
                .thenReturn(elementsExpectedToDelete);

        // actual service call
        directoryService.deleteElements(elementToDeleteUuids, parentDirectoryUuid, "user1");

        // check elements are actually deleted
        verify(directoryElementRepository, times(1)).deleteAllById(elementExpectedToDeleteUuids);
        verify(directoryElementInfosRepository, times(1)).deleteAllById(elementExpectedToDeleteUuids);

        // notifications should be sent for each deleted element
        verify(notificationService, times(1)).emitDeletedElement(element1.getId(), "user1");
        verify(notificationService, times(1)).emitDeletedElement(element2.getId(), "user1");
        verify(notificationService, times(1)).emitDeletedElement(element0.getId(), "user1");
        // notification for updated directory
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(parentDirectoryUuid, true)), null, "user1", null, false, NotificationType.UPDATE_DIRECTORY);
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testDirectoryElementUniqueness() {
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();

        // Insert a new element
        ElementAttributes elementAttributes = DirectoryTestUtils.toElementAttributes(null, "element1", "TYPE", "user1");
        UUID elementUuid = directoryService.createElement(elementAttributes, rootUuid, "User1", false).getElementUuid();

        // Insert the same element in the same directory throws an exception
        DirectoryException directoryException = assertThrows(DirectoryException.class, () -> directoryService.createElement(elementAttributes, rootUuid, "User1", false));
        assertEquals(DIRECTORY_ELEMENT_NAME_CONFLICT, directoryException.getBusinessErrorCode());
        assertEquals(DirectoryException.createElementNameAlreadyExists(elementAttributes.getElementName()).getMessage(), directoryException.getMessage());

        // Insert the same element in the same directory with new name generation does not throw an exception
        ElementAttributes newElementAttributes = directoryService.createElement(elementAttributes, rootUuid, "User1", true);
        assertNotEquals(elementAttributes.getElementName(), newElementAttributes.getElementName());

        // Duplicate an element in the same directory with new name generation does not throw an exception
        newElementAttributes = directoryService.duplicateElement(elementUuid, UUID.randomUUID(), rootUuid, CREATED, "User1");
        assertNotEquals(elementAttributes.getElementName(), newElementAttributes.getElementName());

        // Insert a new element in a new root directory
        UUID root2Uuid = directoryService.createRootDirectory(new RootDirectoryAttributes("root2", "user1", null, null, null, null), "user1").getElementUuid();
        UUID element2Uuid = directoryService.createElement(elementAttributes, root2Uuid, "User1", false).getElementUuid();

        // Duplicate an element in the new root directory with new name generation throw an exception if all retries fail
        InOrder inOrder = inOrder(directoryService);
        when(directoryService.getDuplicateNameCandidate(root2Uuid, elementAttributes.getElementName(), elementAttributes.getType(), "User1")).thenReturn(elementAttributes.getElementName());
        directoryException = assertThrows(DirectoryException.class, () -> directoryService.duplicateElement(element2Uuid, root2Uuid, root2Uuid, CREATED, "User1"));
        assertEquals(DIRECTORY_ELEMENT_NAME_CONFLICT, directoryException.getBusinessErrorCode());
        assertEquals(DirectoryException.createElementNameAlreadyExists(elementAttributes.getElementName()).getMessage(), directoryException.getMessage());
        inOrder.verify(directoryService, calls(MAX_RETRY)).getDuplicateNameCandidate(root2Uuid, elementAttributes.getElementName(), elementAttributes.getType(), "User1");
    }

    @Test
    void testMoveElement() {
        // Create root
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();

        ElementAttributes root2Attributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root2", "user1", null, null, null, null), "user1");
        UUID root2Uuid = root2Attributes.getElementUuid();

        // Insert elements
        ElementAttributes directoryElementAttributes = toElementAttributes(null, "dir", DIRECTORY, "user1");
        UUID dirUuid = directoryService.createElement(directoryElementAttributes, rootUuid, "user1", false).getElementUuid();

        ElementAttributes subDirectoryElementAttributes = toElementAttributes(null, "subDir", DIRECTORY, "user1");
        UUID subDirUuid = directoryService.createElement(subDirectoryElementAttributes, dirUuid, "user1", false).getElementUuid();

        verify(notificationService, times(1)).emitDirectoryChanged(rootUuid, "root", "user1", null, true, NotificationType.ADD_DIRECTORY);
        verify(notificationService, times(1)).emitDirectoryChanged(root2Uuid, "root2", "user1", null, true, NotificationType.ADD_DIRECTORY);
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), List.of("dir"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(dirUuid, false)), List.of("subDir"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        ElementAttributes elementAttributes1 = toElementAttributes(null, "element1", "TYPE1", "user1");
        UUID elementUuid1 = directoryService.createElement(elementAttributes1, subDirUuid, "user1", false).getElementUuid();
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(subDirUuid, false)), List.of("element1"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        ElementAttributes elementAttributes2 = toElementAttributes(null, "element2", "TYPE2", "user1");
        UUID elementUuid2 = directoryService.createElement(elementAttributes2, subDirUuid, "user1", false).getElementUuid();
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(subDirUuid, false)), List.of("element2"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        ElementAttributes elementAttributes3 = toElementAttributes(null, "element3", "TYPE3", "user1");
        UUID elementUuid3 = directoryService.createElement(elementAttributes3, subDirUuid, "user1", false).getElementUuid();
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(subDirUuid, false)), List.of("element3"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        // we move element1 and element2 from subDir to dir
        reset(directoryElementRepository);

        directoryService.moveElementsDirectory(List.of(elementUuid1, elementUuid2), dirUuid, "user1");
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(subDirUuid, false), new DirectoryInfos(dirUuid, false)),
            List.of("element1", "element2"), "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        Optional<DirectoryElementEntity> elementEntity1 = directoryElementRepository.findById(elementUuid1);
        Optional<DirectoryElementEntity> elementEntity2 = directoryElementRepository.findById(elementUuid2);
        Optional<DirectoryElementEntity> elementEntity3 = directoryElementRepository.findById(elementUuid3);
        assertTrue(elementEntity1.isPresent());
        assertTrue(elementEntity2.isPresent());
        assertTrue(elementEntity3.isPresent());
        assertEquals(dirUuid, elementEntity1.get().getParentId());
        assertEquals(dirUuid, elementEntity2.get().getParentId());
        assertEquals(subDirUuid, elementEntity3.get().getParentId());

        // we move dir to root2
        reset(directoryElementRepository);
        directoryService.moveElementsDirectory(List.of(dirUuid), root2Uuid, "user1");
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, false), new DirectoryInfos(root2Uuid, true)),
            List.of("dir"), "user1", null, true, NotificationType.UPDATE_DIRECTORY);
        Optional<DirectoryElementEntity> dirEntity = directoryElementRepository.findById(dirUuid);
        assertTrue(dirEntity.isPresent());
        assertEquals(root2Uuid, dirEntity.get().getParentId());

        // move directory to it's descendent
        List<UUID> list = List.of(dirUuid); // Just for Sonar issue (assertThrows)
        DirectoryException exception1 = assertThrows(DirectoryException.class, () -> directoryService.moveElementsDirectory(list, subDirUuid, "user1"));
        assertEquals(DIRECTORY_MOVE_IN_DESCENDANT_NOT_ALLOWED, exception1.getBusinessErrorCode());
    }

    @Test
    void testMoveInNotExistingDirectory() {
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();
        ElementAttributes elementAttributes = toElementAttributes(null, "element1", "TYPE1", "user1");
        UUID elementUuid = directoryService.createElement(elementAttributes, rootUuid, "user1", false).getElementUuid();

        UUID randomUuid = UUID.randomUUID();
        List<UUID> list = List.of(elementUuid); // Just for Sonar issue (assertThrows)
        DirectoryException exception3 = assertThrows(DirectoryException.class, () -> directoryService.moveElementsDirectory(list, randomUuid, "user1"));
        assertEquals(DirectoryException.createElementNotFound(DIRECTORY, randomUuid).getMessage(), exception3.getMessage());
    }

    @Test
    void testMoveInNotDirectory() {
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();

        ElementAttributes elementAttributes1 = toElementAttributes(null, "element1", "TYPE1", "user1");
        UUID elementUuid1 = directoryService.createElement(elementAttributes1, rootUuid, "user1", false).getElementUuid();
        ElementAttributes elementAttributes2 = toElementAttributes(null, "element2", "TYPE2", "user1");
        UUID elementUuid2 = directoryService.createElement(elementAttributes2, rootUuid, "user1", false).getElementUuid();

        List<UUID> list = List.of(elementUuid1); // Just for Sonar issue (assertThrows)
        DirectoryException exception2 = assertThrows(DirectoryException.class, () -> directoryService.moveElementsDirectory(list, elementUuid2, "user1"));
        assertEquals(DIRECTORY_NOT_DIRECTORY, exception2.getBusinessErrorCode());
    }

    @Test
    void testSetDirectoryPermissionsNotifiesParentAndDirectory() {
        UUID rootUuid = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1")
                .getElementUuid();
        UUID directoryUuid = directoryService.createElement(toElementAttributes(null, "dir", DIRECTORY, "user1"), rootUuid, "user1", false)
                .getElementUuid();
        reset(notificationService);

        directoryService.setDirectoryPermissions(directoryUuid, List.of(), "user1");

        verify(notificationService).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), null, "user1", null, false, NotificationType.UPDATE_DIRECTORY);
        verify(notificationService).emitDirectoryChanged(List.of(new DirectoryInfos(directoryUuid, false)), null, "user1", null, false, NotificationType.UPDATE_DIRECTORY);
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testCreateExistingElementNotification() {
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();
        reset(notificationService);

        // create first element "element1"
        ElementAttributes elementAttributes = toElementAttributes(null, "element1", "TYPE1", "user1");
        directoryService.createElement(elementAttributes, rootUuid, "user1", true);
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), List.of(elementAttributes.getElementName()),
            "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        // create second element "element1" renamed "element1(1)"
        directoryService.createElement(elementAttributes, rootUuid, "user1", true);
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), List.of(elementAttributes.getElementName() + "(1)"),
            "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        verifyNoMoreInteractions(notificationService);
    }

    @Test
    void testDuplicateElementNotification() {
        ElementAttributes rootAttributes = directoryService.createRootDirectory(new RootDirectoryAttributes("root", "user1", null, null, null, null), "user1");
        UUID rootUuid = rootAttributes.getElementUuid();
        reset(notificationService);

        // create first element "element1"
        ElementAttributes elementAttributes = toElementAttributes(null, "element1", "TYPE1", "user1");
        ElementAttributes newElementAttributes = directoryService.createElement(elementAttributes, rootUuid, "user1", true);
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), List.of(elementAttributes.getElementName()),
            "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        // duplicate "element1" renamed "element1(1)"
        directoryService.duplicateElement(newElementAttributes.getElementUuid(), UUID.randomUUID(), rootUuid, CREATED, "user1");
        verify(notificationService, times(1)).emitDirectoryChanged(List.of(new DirectoryInfos(rootUuid, true)), List.of(elementAttributes.getElementName() + "(1)"),
            "user1", null, false, NotificationType.UPDATE_DIRECTORY);

        verifyNoMoreInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void getElementTypes(boolean strictMode) {
        UUID thirdId = UUID.randomUUID();
        DirectoryElementEntity e1 = new DirectoryElementEntity();
        e1.setId(ELEMENT_ID_1);
        e1.setType(TYPE_01);
        DirectoryElementEntity e2 = new DirectoryElementEntity();
        e2.setId(ELEMENT_ID_2);
        e2.setType(TYPE_01);
        DirectoryElementEntity e3 = new DirectoryElementEntity();
        e3.setId(thirdId);
        e3.setType(TYPE_02);
        List<UUID> ids = List.of(ELEMENT_ID_1, ELEMENT_ID_2, thirdId, ELEMENT_ID_1);
        when(directoryRepositoryService.findAllByIdIn(ids)).thenReturn(List.of(e1, e2, e3));

        assertEquals(Map.of(TYPE_01, List.of(ELEMENT_ID_1, ELEMENT_ID_2), TYPE_02, List.of(thirdId)),
            directoryService.getElementTypes(ids, strictMode));
        verify(directoryRepositoryService).findAllByIdIn(ids);
    }

    @Test
    void getElementTypesWithMissingElements() {
        DirectoryElementEntity element = new DirectoryElementEntity();
        element.setId(ELEMENT_ID_1);
        element.setType(TYPE_01);
        List<UUID> ids = List.of(ELEMENT_ID_1, ELEMENT_ID_2);
        when(directoryRepositoryService.findAllByIdIn(ids)).thenReturn(List.of(element));

        DirectoryException exception = assertThrows(DirectoryException.class, () -> directoryService.getElementTypes(ids, true));
        assertEquals(DIRECTORY_SOME_ELEMENTS_ARE_MISSING, exception.getBusinessErrorCode());
        assertEquals(Map.of(TYPE_01, List.of(ELEMENT_ID_1)), directoryService.getElementTypes(ids, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void getElementTypesWithNoElements(boolean strictMode) {
        when(directoryRepositoryService.findAllByIdIn(List.of())).thenReturn(List.of());
        assertEquals(Map.of(), directoryService.getElementTypes(List.of(), strictMode));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void getElementNames(Boolean strictMode) {
        DirectoryElementEntity e1 = new DirectoryElementEntity();
        e1.setId(ELEMENT_ID_1);
        e1.setName(ELEMENT_NAME_1);

        DirectoryElementEntity e2 = new DirectoryElementEntity();
        e2.setId(ELEMENT_ID_2);
        e2.setName(ELEMENT_NAME_2);

        when(directoryRepositoryService.findAllByIdIn(List.of(ELEMENT_ID_1, ELEMENT_ID_2)))
            .thenReturn(List.of(e1, e2));

        List<UUID> elementIds = List.of(ELEMENT_ID_1, ELEMENT_ID_2);
        Map<UUID, String> expectedElementNamesMap = Map.of(
            ELEMENT_ID_1, ELEMENT_NAME_1,
            ELEMENT_ID_2, ELEMENT_NAME_2
        );
        Map<UUID, String> elementNamesMap = directoryService.getElementNames(elementIds, strictMode);
        assertEquals(expectedElementNamesMap, elementNamesMap);

        // verify repository is called
        verify(directoryRepositoryService, times(1)).findAllByIdIn(elementIds);
    }

    @Test
    void getElementNamesWithNotFoundElementsWithStrictMode() {
        DirectoryElementEntity e1 = new DirectoryElementEntity();
        e1.setId(ELEMENT_ID_1);
        e1.setName(ELEMENT_NAME_1);

        when(directoryRepositoryService.findAllByIdIn(List.of(ELEMENT_ID_1, ELEMENT_ID_2)))
            .thenReturn(List.of(e1));

        List<UUID> elementIds = List.of(ELEMENT_ID_1, ELEMENT_ID_2);

        // with strictMode = true, throws exception
        DirectoryException exception = assertThrows(
            DirectoryException.class,
            () -> directoryService.getElementNames(elementIds, true));
        assertEquals(
            DirectoryBusinessErrorCode.DIRECTORY_SOME_ELEMENTS_ARE_MISSING,
            exception.getBusinessErrorCode()
        );

        // verify repository is called
        verify(directoryRepositoryService, times(1)).findAllByIdIn(elementIds);
    }

    @Test
    void getElementNamesWithNotFoundElementsWithoutStrictMode() {
        DirectoryElementEntity e1 = new DirectoryElementEntity();
        e1.setId(ELEMENT_ID_1);
        e1.setName(ELEMENT_NAME_1);

        when(directoryRepositoryService.findAllByIdIn(List.of(ELEMENT_ID_1, ELEMENT_ID_2)))
            .thenReturn(List.of(e1));

        List<UUID> elementIds = List.of(ELEMENT_ID_1, ELEMENT_ID_2);
        Map<UUID, String> expectedElementNamesMap = Map.of(ELEMENT_ID_1, ELEMENT_NAME_1);

        // with strictMode = false, returns only found elements
        Map<UUID, String> elementNamesMap = directoryService.getElementNames(elementIds, false);
        assertEquals(expectedElementNamesMap, elementNamesMap);

        // verify repository is called
        verify(directoryRepositoryService, times(1)).findAllByIdIn(elementIds);
    }
}
