/**
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import lombok.NonNull;
import org.gridsuite.directory.server.dto.*;
import org.gridsuite.directory.server.dto.elasticsearch.DirectoryElementInfos;
import org.gridsuite.directory.server.error.DirectoryException;
import org.gridsuite.directory.server.repository.DirectoryElementEntity;
import org.gridsuite.directory.server.repository.DirectoryElementRepository;
import org.gridsuite.directory.server.repository.ReferenceContainerEmbeddable;
import org.gridsuite.directory.server.repository.ReferenceEmbeddable;
import org.gridsuite.directory.server.services.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.lang.Boolean.TRUE;
import static java.util.function.Predicate.not;
import static org.gridsuite.directory.server.dto.DirectoryElementStatus.CREATED;
import static org.gridsuite.directory.server.dto.ElementAttributes.toElementAttributes;
import static org.gridsuite.directory.server.dto.ElementAttributes.toElementAttributesWithReferences;
import static org.gridsuite.directory.server.dto.ReferenceAttributes.ReferenceType;
import static org.gridsuite.directory.server.error.DirectoryBusinessErrorCode.*;

/**
 * @author Nicolas Noir <nicolas.noir at rte-france.com>
 * @author Chamseddine Benhamed <chamseddine.benhamed at rte-france.com>
 * @author Etienne Homer <etienne.homer at rte-france.com>
 */
@Service
public class DirectoryService {
    public static final String DIRECTORY = "DIRECTORY";
    public static final String ELEMENT = "ELEMENT";
    public static final String REFERENCE = "REFERENCE";
    private static final int ES_PAGE_MAX_SIZE = 50;
    static final int MAX_RETRY = 3;
    static final int DELAY_RETRY = 50;

    private final NotificationService notificationService;
    private final DirectoryRepositoryService repositoryService;
    private final RoleService roleService;

    private final DirectoryElementRepository directoryElementRepository;
    private final DirectoryElementInfosService directoryElementInfosService;
    private final TimerService timerService;
    private final PermissionService permissionService;

    public DirectoryService(DirectoryRepositoryService repositoryService,
                            NotificationService notificationService,
                            DirectoryElementRepository directoryElementRepository,
                            DirectoryElementInfosService directoryElementInfosService,
                            TimerService timerService,
                            RoleService roleService,
                            PermissionService permissionService) {
        this.repositoryService = repositoryService;
        this.notificationService = notificationService;
        this.directoryElementRepository = directoryElementRepository;
        this.directoryElementInfosService = directoryElementInfosService;
        this.timerService = timerService;
        this.roleService = roleService;
        this.permissionService = permissionService;
    }

    //TODO: this consumer is the kept here at the moment, but it will be moved to explore server later on
    @Transactional
    public void studyCreatedNotification(UUID studyUuid, String errorMessage, String userId) {
        UUID parentUuid = repositoryService.getParentUuid(studyUuid);
        DirectoryElementEntity elementEntity = getDirectoryElementEntity(studyUuid);
        if (errorMessage != null && elementEntity.getName() != null) {
            deleteElement(toElementAttributes(elementEntity), userId);
        } else {
            elementEntity.setStatus(CREATED);
        }
        // At study creation, if the corresponding element doesn't exist here yet and doesn't have parent
        // then avoid sending a notification without directory
        if (parentUuid != null) {
            notifyDirectoryHasChanged(new DirectoryUpdateInfos().contentUpdated(parentUuid), elementNames(elementEntity.getName()), userId, errorMessage, false);
        }
    }

    @Transactional
    public ElementAttributes createElement(ElementAttributes elementAttributes, UUID parentDirectoryUuid, String userId, boolean generateNewName) {
        return createElementWithNotif(elementAttributes, parentDirectoryUuid, userId, generateNewName);
    }

    private ElementAttributes createElementWithNotif(ElementAttributes elementAttributes, UUID parentDirectoryUuid, String userId, boolean generateNewName) {
        if (elementAttributes.getType().equals(DIRECTORY) && elementAttributes.getElementName().isBlank()) {
            throw DirectoryException.of(DIRECTORY_ELEMENT_NAME_BLANK, "Directory name must not be blank");
        }
        assertDirectoryExist(parentDirectoryUuid);
        DirectoryElementEntity elementEntity = insertElement(elementAttributes, parentDirectoryUuid, userId, generateNewName);
        if (DIRECTORY.equals(elementAttributes.getType())) {
            permissionService.grantOwnerManagePermission(elementEntity.getId(), userId);
            //Grants write permission for all users on created element
            permissionService.grantWritePermissionToAllUsers(elementEntity.getId());
        }

        // Here we know that parentDirectoryUuid can't be null
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos().contentUpdated(parentDirectoryUuid);
        if (DIRECTORY.equals(elementAttributes.getType())) {
            subdirectoriesUpdated(updateInfos, parentDirectoryUuid);
        }
        notifyDirectoryHasChanged(updateInfos, elementEntity.getName(), userId);

        return toElementAttributesWithReferences(elementEntity);
    }

    public ElementAttributes duplicateElement(UUID elementId, UUID newElementId, UUID targetDirectoryId, DirectoryElementStatus elementStatus, String userId) {
        DirectoryElementEntity directoryElementEntity = directoryElementRepository.findById(elementId)
            .orElseThrow(() -> DirectoryException.createElementNotFound(ELEMENT, elementId));
        String elementType = directoryElementEntity.getType();
        UUID parentDirectoryUuid = targetDirectoryId != null ? targetDirectoryId : directoryElementEntity.getParentId();
        ElementAttributes elementAttributes = ElementAttributes.builder()
            .type(elementType)
            .elementUuid(newElementId)
            .owner(userId)
            .description(directoryElementEntity.getDescription())
            .elementName(directoryElementEntity.getName())
            .status(elementStatus)
            .build();

        assertDirectoryExist(parentDirectoryUuid);
        DirectoryElementEntity elementEntity = insertElement(elementAttributes, parentDirectoryUuid, userId, true);

        // Here we know that parentDirectoryUuid can't be null
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos().contentUpdated(parentDirectoryUuid);
        if (DIRECTORY.equals(elementType)) {
            subdirectoriesUpdated(updateInfos, parentDirectoryUuid);
        }
        notifyDirectoryHasChanged(updateInfos, elementEntity.getName(), userId);

        return toElementAttributes(elementEntity);
    }

    private void assertRootDirectoryNotExist(String rootName) {
        if (repositoryService.isRootDirectoryExist(rootName)) {
            throw DirectoryException.of(DIRECTORY_ELEMENT_NAME_CONFLICT, "Root directory '%s' already exists", rootName);
        }
    }

    private void assertDirectoryExist(UUID dirUuid) {
        if (!getElement(dirUuid).getType().equals(DIRECTORY)) {
            throw DirectoryException.of(DIRECTORY_NOT_DIRECTORY, "Element '%s' is not a directory", dirUuid);
        }
    }

    private DirectoryElementEntity insertElement(ElementAttributes elementAttributes, UUID parentDirectoryUuid) {
        return insertElement(elementAttributes, parentDirectoryUuid, null, false);
    }

    private DirectoryElementEntity insertElement(ElementAttributes elementAttributes, UUID parentDirectoryUuid, String userId, boolean generateNewName) {
        //We need to limit the precision to avoid database precision storage limit issue (postgres has a precision of 6 digits while h2 can go to 9)
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        DirectoryElementEntity elementEntity = new DirectoryElementEntity(elementAttributes.getElementUuid() == null ? UUID.randomUUID() : elementAttributes.getElementUuid(),
            parentDirectoryUuid,
            elementAttributes.getElementName(),
            elementAttributes.getType(),
            elementAttributes.getOwner(),
            elementAttributes.getDescription(),
            now,
            now,
            elementAttributes.getOwner(),
            elementAttributes.getReferences().stream().map(this::createReferenceEntity).toList(),
            elementAttributes.getStatus() != null ? elementAttributes.getStatus() : CREATED);

        return tryInsertElement(elementEntity, parentDirectoryUuid, userId, generateNewName);
    }

    private DirectoryElementEntity tryInsertElement(DirectoryElementEntity elementEntity, UUID parentDirectoryUuid, String userId, boolean generateNewName) {
        int retryCount = 0;
        String baseElementName = elementEntity.getName();
        do {
            try {
                if (generateNewName) {
                    elementEntity.setName(getDuplicateNameCandidate(parentDirectoryUuid, baseElementName, elementEntity.getType(), userId));
                }
                return repositoryService.saveElement(elementEntity);
            } catch (DataIntegrityViolationException _) {
                if (generateNewName) {
                    retryCount++;
                } else {
                    break;
                }
            }
        } while (retryCount < MAX_RETRY && timerService.doPause(DELAY_RETRY));

        throw DirectoryException.createElementNameAlreadyExists(elementEntity.getName());
    }

    @Transactional
    public ElementAttributes createRootDirectory(RootDirectoryAttributes rootDirectoryAttributes, String userId) {
        return createRootDirectoryWithNotif(rootDirectoryAttributes, userId);
    }

    private ElementAttributes createRootDirectoryWithNotif(RootDirectoryAttributes rootDirectoryAttributes, String userId) {
        if (rootDirectoryAttributes.getElementName().isBlank()) {
            throw DirectoryException.of(DIRECTORY_ELEMENT_NAME_BLANK, "Root directory name must not be blank");
        }

        assertRootDirectoryNotExist(rootDirectoryAttributes.getElementName());
        ElementAttributes elementAttributes = toElementAttributes(insertElement(toElementAttributes(rootDirectoryAttributes), null));
        UUID elementUuid = elementAttributes.getElementUuid();
        permissionService.grantOwnerManagePermission(elementUuid, userId);
        permissionService.grantWritePermissionToAllUsers(elementUuid);
        notifyDirectoryHasChanged(new DirectoryUpdateInfos().rootUpdated(elementUuid), elementAttributes.getElementName(), userId);
        return elementAttributes;
    }

    @Transactional
    public void createElementInDirectoryPath(String directoryPath, ElementAttributes elementAttributes, String userId) {
        String[] directoryPathSplit = directoryPath.split("/");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID currentDirectoryUuid;
        UUID parentDirectoryUuid = null;

        for (String s : directoryPathSplit) {
            currentDirectoryUuid = getDirectoryUuid(s, parentDirectoryUuid);
            //create the directory if it doesn't exist
            if (currentDirectoryUuid == null) {
                //we create the root directory if it doesn't exist
                if (parentDirectoryUuid == null) {
                    parentDirectoryUuid = createRootDirectoryWithNotif(
                        new RootDirectoryAttributes(
                            s,
                            userId,
                            null,
                            now,
                            now,
                            userId),
                        userId).getElementUuid();
                } else {
                    //and then we create the rest of the path
                    parentDirectoryUuid = createElementWithNotif(
                        toElementAttributes(UUID.randomUUID(), s, DIRECTORY, userId, 0L, null, now, now, userId, CREATED, true),
                        parentDirectoryUuid,
                        userId, false).getElementUuid();
                }
            } else {
                parentDirectoryUuid = currentDirectoryUuid;
            }
        }
        insertElement(elementAttributes, parentDirectoryUuid);
    }

    private Map<UUID, Long> getSubDirectoriesCounts(List<UUID> subDirectories, List<String> types, String userId) {
        List<UUID> readableSubDirectories = subDirectories.stream().filter(dirId -> permissionService.hasReadPermissions(userId, List.of(dirId))).toList();
        return repositoryService.findAllByParentIdInAndTypeIn(readableSubDirectories, types).stream()
            .filter(child -> permissionService.hasReadPermissions(userId, List.of(child.getId())))
            .collect(Collectors.groupingBy(
                DirectoryElementRepository.ElementParentage::getParentId,
                Collectors.counting()
            ));
    }

    @Transactional(readOnly = true)
    public List<ElementAttributes> getDirectoryElements(UUID directoryUuid, List<String> types, Boolean recursive, String userId) {
        if (!permissionService.hasReadPermissions(userId, List.of(directoryUuid))) {
            return List.of();
        }
        ElementAttributes elementAttributes = getElement(directoryUuid);
        if (elementAttributes == null) {
            throw DirectoryException.createElementNotFound(DIRECTORY, directoryUuid);
        }
        if (!elementAttributes.getType().equals(DIRECTORY)) {
            return List.of();
        }
        if (TRUE.equals(recursive)) {
            List<UUID> descendentsUuids = repositoryService.findAllDescendantsUuids(directoryUuid).stream().toList();
            if (descendentsUuids.isEmpty()) {
                return List.of();
            }
            // Need to load references for all descendents (no N+1 -> only one query)
            List<DirectoryElementEntity> descendents = directoryElementRepository.findAllWithReferencesByIdIn(descendentsUuids);
            Boolean hasWritePermission = permissionService.hasWritePermission(userId, List.of(directoryUuid));
            return descendents
                .stream()
                .filter(e -> (types.isEmpty() || types.contains(e.getType())) && permissionService.hasReadPermissions(userId, List.of(e.getId())))
                .map(entity -> {
                    if (entity.getType().equals(DIRECTORY)) {
                        boolean subDirectoryHasWritePermission = permissionService.hasWritePermission(userId, List.of(entity.getId()));
                        return ElementAttributes.toElementAttributesWithReferences(entity, subDirectoryHasWritePermission);
                    } else {
                        return ElementAttributes.toElementAttributesWithReferences(entity, hasWritePermission);
                    }
                })
                .toList();
        } else {
            return getAllDirectoryElementsStream(directoryUuid, types, userId).toList();
        }
    }

    private Stream<ElementAttributes> getOnlyElementsStream(UUID directoryUuid, List<String> types, String userId) {
        return getAllDirectoryElementsStream(directoryUuid, types, userId)
            .filter(elementAttributes -> !elementAttributes.getType().equals(DIRECTORY));
    }

    private Stream<ElementAttributes> getAllDirectoryElementsStream(UUID directoryUuid, List<String> types, String userId) {
        boolean hasWritePermission = directoryUuid != null && permissionService.hasWritePermission(userId, List.of(directoryUuid));
        List<DirectoryElementEntity> directoryElements = repositoryService.findAllByParentId(directoryUuid);
        Map<UUID, Long> subdirectoriesCountsMap = getSubDirectoriesCountsMap(types, directoryElements, userId);
        return directoryElements
            .stream()
            .filter(e -> (e.getType().equals(DIRECTORY) || types.isEmpty()
                    || types.contains(e.getType())) && permissionService.hasReadPermissions(userId, List.of(e.getId())))
            .map(e ->
                    toElementAttributesWithPermission(e, subdirectoriesCountsMap.getOrDefault(e.getId(), 0L),
                            hasWritePermission, userId));
    }

    private ElementAttributes toElementAttributesWithPermission(DirectoryElementEntity directoryElementEntity,
                                                                Long subdirectoriesCounts, boolean initialWritePermission,
                                                                String userId) {
        boolean hasWritePermission = initialWritePermission;
        if (DIRECTORY.equals(directoryElementEntity.getType())) {
            hasWritePermission = permissionService.hasWritePermission(userId, List.of(directoryElementEntity.getId()));
        }
        return toElementAttributesWithReferences(directoryElementEntity, subdirectoriesCounts, hasWritePermission);
    }

    public List<ElementAttributes> getRootDirectories(List<String> types, String userId) {

        List<DirectoryElementEntity> directoryElements = repositoryService.findRootDirectories();

        if (!roleService.isUserExploreAdmin()) {
            directoryElements = directoryElements.stream().filter(directoryElementEntity -> permissionService.hasReadPermissions(userId, List.of(directoryElementEntity.getId()))).toList();
        }
        Map<UUID, Long> subdirectoriesCountsMap = getSubDirectoriesCountsMap(types, directoryElements, userId);
        return directoryElements.stream()
            .map(e ->
                    toElementAttributes(e, subdirectoriesCountsMap.getOrDefault(e.getId(), 0L),
                            permissionService.hasWritePermission(userId, List.of(e.getId()))))
            .toList();
    }

    private Map<UUID, Long> getSubDirectoriesCountsMap(List<String> types, List<DirectoryElementEntity> directoryElements, String userId) {
        return getSubDirectoriesCounts(directoryElements.stream().map(DirectoryElementEntity::getId).toList(), types, userId);
    }

    public void updateElement(UUID elementUuid, ElementAttributes newElementAttributes, String userId) {
        DirectoryElementEntity directoryElement = getDirectoryElementEntity(elementUuid);
        if (!directoryElement.isAttributesUpdatable(newElementAttributes, userId) ||
                // null name are allowed and may be duplicated (when the name is stored elsewhere like the network modifications)
                directoryElement.getName() != null && newElementAttributes.getElementName() != null && !directoryElement.getName().equals(newElementAttributes.getElementName()) &&
                directoryHasElementOfNameAndType(directoryElement.getParentId(), newElementAttributes.getElementName(), directoryElement.getType(), userId)) {
            throw DirectoryException.of(DIRECTORY_PERMISSION_DENIED,
                "Update forbidden for element '%s': invalid permissions or duplicate name",
                directoryElement.getId());
        }

        DirectoryElementEntity elementEntity = repositoryService.saveElement(directoryElement.update(newElementAttributes));

        notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(elementEntity), elementEntity.getName(), userId);
    }

    @Transactional
    public void createElementReferences(UUID elementUuid, List<ReferenceAttributes> referencesAttributes, boolean recreate, String userId) {
        DirectoryElementEntity directoryElementEntity = getDirectoryElementEntity(elementUuid);
        for (ReferenceAttributes referenceAttributes : referencesAttributes) {
            Optional<ReferenceEmbeddable> reference = directoryElementEntity.getReference(referenceAttributes.getReferenceId());
            if (reference.isPresent()) {
                if (recreate) {
                    directoryElementEntity.removeReference(referenceAttributes.getReferenceId());
                } else {
                    throw DirectoryException.of(DIRECTORY_REFERENCE_ALREADY_EXISTS, "Reference '%s' already exists for element '%s'", referenceAttributes.getReferenceId(), elementUuid);
                }
            }
            directoryElementEntity.addReference(createReferenceEntity(referenceAttributes));
        }
        notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(directoryElementEntity), directoryElementEntity.getName(), userId);
    }

    private ReferenceEmbeddable createReferenceEntity(ReferenceAttributes referenceAttributes) {
        return new ReferenceEmbeddable(
            referenceAttributes.getReferenceId(),
            createReferencePathEntity(referenceAttributes.getReferenceContainer()),
            referenceAttributes.getReferenceType().name()
        );
    }

    private ReferenceContainerEmbeddable createReferencePathEntity(ReferenceContainer referenceId) {
        return new ReferenceContainerEmbeddable(referenceId.getRootContainerId(), referenceId.getContainerId());
    }

    @Transactional
    public void updateElementReferences(@NonNull UUID elementId, @NonNull List<ReferenceAttributes> referencesAttributes, String userId) {
        DirectoryElementEntity directoryElementEntity = getDirectoryElementEntity(elementId);
        referencesAttributes.forEach(referenceAttributes -> {
            ReferenceEmbeddable reference = directoryElementEntity.getReference(referenceAttributes.getReferenceId())
                .orElseThrow(() -> DirectoryException.createElementNotFound(REFERENCE, referenceAttributes.getReferenceId()));
            reference.setReferenceContainer(createReferencePathEntity(referenceAttributes.getReferenceContainer()));
            reference.setReferenceType(referenceAttributes.getReferenceType().name());
        });
        notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(directoryElementEntity), directoryElementEntity.getName(), userId);
    }

    @Transactional
    public void deleteElementReferences(UUID elementUuid, List<UUID> referenceUuids, String userId) {
        DirectoryElementEntity directoryElementEntity = getDirectoryElementEntity(elementUuid);
        referenceUuids.forEach(directoryElementEntity::removeReference);
        notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(directoryElementEntity), directoryElementEntity.getName(), userId);
    }

    @Transactional
    public void elementUpdatedNotification(UUID elementUuid, Instant lastModificationDate, String lastModifiedBy, boolean onlyMetadata) {
        DirectoryElementEntity elementToUpdate = getDirectoryElementEntity(elementUuid);
        if (onlyMetadata) {
            notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(elementToUpdate), elementToUpdate.getName(), lastModifiedBy);
        } else {
            elementToUpdate.updateModificationAttributes(lastModifiedBy, lastModificationDate);
        }
        if (!elementToUpdate.getReferences().isEmpty()) {
            notifySharedElementHasChanged(elementToUpdate, onlyMetadata, lastModifiedBy);
        }
    }

    private void notifySharedElementHasChanged(DirectoryElementEntity sharedElement, boolean onlyMetadata, String userId) {
        Map<ReferenceType, List<ReferenceAttributes>> referencesByType = ElementAttributes.toReferencesAttributesByType(sharedElement);
        if (referencesByType.values().stream().anyMatch(not(List::isEmpty))) {
            notificationService.emitSharedElementChanged(sharedElement.getId(), referencesByType, onlyMetadata, userId);
        }
    }

    private record MovedElement(UUID elementUuid, UUID parentDirectoryUuid, String elementName, boolean isDirectory) { }

    @Transactional
    public void moveElementsDirectory(List<UUID> elementsUuids, UUID newDirectoryUuid, String userId) {
        validateNewDirectory(newDirectoryUuid);

        List<MovedElement> movedElements = elementsUuids.stream()
                .map(uuid -> moveElementDirectory(getDirectoryElementEntity(uuid), newDirectoryUuid, userId))
                .filter(Objects::nonNull)
                .toList();

        if (movedElements.isEmpty()) {
            return;
        }
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos().contentUpdated(newDirectoryUuid);
        movedElements.forEach(e -> {
            if (e.parentDirectoryUuid() == null) {
                updateInfos.rootUpdated(e.elementUuid()); // a moved root directory is no longer a root
            } else {
                updateInfos.contentUpdated(e.parentDirectoryUuid());
            }
        });
        boolean isDirectoryMoving = movedElements.stream().anyMatch(MovedElement::isDirectory);
        if (isDirectoryMoving) {
            // the old and new parents gained or lost subdirectories
            movedElements.stream()
                .filter(MovedElement::isDirectory)
                .map(MovedElement::parentDirectoryUuid)
                .filter(Objects::nonNull)
                .forEach(directoryUuid -> subdirectoriesUpdated(updateInfos, directoryUuid));
            subdirectoriesUpdated(updateInfos, newDirectoryUuid);
        }
        notifyDirectoryHasChanged(updateInfos, movedElements.stream().map(MovedElement::elementName).toList(), userId, null, isDirectoryMoving);
    }

    private MovedElement moveElementDirectory(DirectoryElementEntity element, UUID newDirectoryUuid, String userId) {

        if (Objects.equals(element.getParentId(), newDirectoryUuid)) { // Same directory ?
            return null;
        }

        UUID oldParentDirectoryUuid = element.getParentId();
        boolean isDirectory = DIRECTORY.equals(element.getType());
        List<DirectoryElementEntity> descendents = isDirectory ? repositoryService.findAllDescendants(element.getId()).stream().toList() : List.of();

        // validate move elements
        validateElementForMove(element, newDirectoryUuid, descendents.stream().map(DirectoryElementEntity::getId).collect(Collectors.toSet()), userId);

        // we update the parent of the moving element
        updateElementParentDirectory(element, newDirectoryUuid);

        // reindex descendents
        repositoryService.reindexElements(descendents);

        return new MovedElement(element.getId(), oldParentDirectoryUuid, element.getName(), isDirectory);

    }

    private void validateElementForMove(DirectoryElementEntity element, UUID newDirectoryUuid, Set<UUID> descendentsUuids, String userId) {
        if (newDirectoryUuid == element.getId() || descendentsUuids.contains(newDirectoryUuid)) {
            throw DirectoryException.of(DIRECTORY_MOVE_IN_DESCENDANT_NOT_ALLOWED,
                "Cannot move element '%s' into one of its descendants",
                element.getId());
        }

        if (element.getName() != null && directoryHasElementOfNameAndType(newDirectoryUuid, element.getName(), element.getType(), userId)) {
            throw DirectoryException.createElementNameAlreadyExists(element.getName());
        }
    }

    private void updateElementParentDirectory(DirectoryElementEntity element, UUID newDirectoryUuid) {
        element.setParentId(newDirectoryUuid);
        repositoryService.saveElement(element);
    }

    private void validateNewDirectory(UUID newDirectoryUuid) {
        DirectoryElementEntity newDirectory = repositoryService.getElementEntity(newDirectoryUuid)
            .orElseThrow(() -> DirectoryException.createElementNotFound(DIRECTORY, newDirectoryUuid));

        if (!newDirectory.getType().equals(DIRECTORY)) {
            throw DirectoryException.of(DIRECTORY_NOT_DIRECTORY, "Target '%s' is not a directory", newDirectoryUuid);
        }
    }

    private boolean directoryHasElementOfNameAndType(UUID directoryUUID, String elementName, String elementType, String userId) {
        return getOnlyElementsStream(directoryUUID, List.of(elementType), userId)
            .anyMatch(
                e -> e.getElementName().equals(elementName)
            );
    }

    @Transactional
    public void deleteElement(UUID elementUuid, String userId) {
        deleteElementWithNotif(elementUuid, userId);
    }

    private void deleteElementWithNotif(UUID elementUuid, String userId) {
        ElementAttributes elementAttributes = getElement(elementUuid);

        UUID parentUuid = repositoryService.getParentUuid(elementUuid);
        deleteElement(elementAttributes, userId);
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos().elementUpdated(elementUuid, parentUuid);
        if (parentUuid != null && DIRECTORY.equals(elementAttributes.getType())) {
            subdirectoriesUpdated(updateInfos, parentUuid);
        }
        notifyDirectoryHasChanged(updateInfos, elementAttributes.getElementName(), userId);
    }

    private void deleteElement(ElementAttributes elementAttributes, String userId) {
        if (elementAttributes.getType().equals(DIRECTORY)) {
            deleteSubElements(elementAttributes.getElementUuid(), userId);
        }
        repositoryService.deleteElement(elementAttributes.getElementUuid());
        permissionService.deleteAllPermissionsForElement(elementAttributes.getElementUuid());
        notificationService.emitDeletedElement(elementAttributes.getElementUuid(), userId);
    }

    private void deleteSubElements(UUID directoryUuid, String userId) {
        repositoryService.findAllByParentId(directoryUuid)
            .forEach(entity -> deleteElement(toElementAttributes(entity), userId));
    }

    /**
     * Method to delete multiple elements within a single repository - DIRECTORIES can't be deleted this way
     *
     * @param elementsUuids       list of elements uuids to delete
     * @param parentDirectoryUuid expected parent uuid of each element - element with another parent UUID won't be deleted
     * @param userId              user making the deletion
     */
    public void deleteElements(List<UUID> elementsUuids, UUID parentDirectoryUuid, String userId) {
        // getting elements by "elementUuids", filtered if they don't belong to parentDirectoryUuid, or if they are directories
        List<ElementAttributes> elementsAttributesToDelete = repositoryService.getElementEntities(elementsUuids, parentDirectoryUuid).stream()
            .map(ElementAttributes::toElementAttributes)
            .toList();

        // deleting all elements
        repositoryService.deleteElements(elementsAttributesToDelete.stream().map(ElementAttributes::getElementUuid).toList());

        // extracting elementUuids from this list, to send element deletion notifications
        elementsAttributesToDelete.stream()
            .map(ElementAttributes::getElementUuid)
            .forEach(elementUuid -> notificationService.emitDeletedElement(elementUuid, userId));

        // sending directory update notification
        notifyDirectoryHasChanged(new DirectoryUpdateInfos().contentUpdated(parentDirectoryUuid), null, userId);
    }

    /***
     * Retrieve path of an element
     * @param elementUuid element uuid
     * @return ElementAttributes of element and all it's parents up to root directory
     */
    public List<ElementAttributes> getPath(UUID elementUuid) {
        List<ElementAttributes> path = repositoryService.getPath(elementUuid).stream().map(ElementAttributes::toElementAttributes).toList();
        if (path.isEmpty()) {
            throw DirectoryException.createElementNotFound(ELEMENT, elementUuid);
        }
        return path;
    }

    /***
     * Retrieve the path of several elements at once
     * @param elementUuids elements uuids
     * @return the path of each element, indexed by element uuid.
     */
    public Map<UUID, List<ElementAttributes>> getPaths(List<UUID> elementUuids) {
        Map<UUID, List<DirectoryElementEntity>> pathsCache = new HashMap<>();
        Map<UUID, List<ElementAttributes>> paths = new HashMap<>();
        elementUuids.stream().distinct().forEach(elementUuid -> {
            List<ElementAttributes> path = repositoryService.getPath(elementUuid, pathsCache).stream()
                .map(ElementAttributes::toElementAttributes)
                .toList();
            if (!path.isEmpty()) {
                paths.put(elementUuid, path);
            }
        });
        return paths;
    }

    public String getElementName(UUID elementUuid) {
        DirectoryElementEntity element = repositoryService.getElementEntity(elementUuid)
            .orElseThrow(() -> DirectoryException.createElementNotFound(ELEMENT, elementUuid));
        return element.getName();
    }

    public Map<UUID, String> getElementNames(List<UUID> elementUuids, boolean strictMode) {
        List<DirectoryElementEntity> elements = repositoryService.findAllByIdIn(elementUuids);
        if (strictMode && elements.size() != elementUuids.stream().distinct().count()) {
            throw DirectoryException.of(DIRECTORY_SOME_ELEMENTS_ARE_MISSING, "Some requested elements are missing");
        }
        return elements.stream().collect(Collectors.toMap(DirectoryElementEntity::getId, DirectoryElementEntity::getName));
    }

    public Map<String, List<UUID>> getElementTypes(List<UUID> elementUuids, boolean strictMode) {
        List<DirectoryElementEntity> elements = repositoryService.findAllByIdIn(elementUuids);
        if (strictMode && elements.size() != elementUuids.stream().distinct().count()) {
            throw DirectoryException.of(DIRECTORY_SOME_ELEMENTS_ARE_MISSING, "Some requested elements are missing");
        }
        return elements.stream().collect(Collectors.groupingBy(DirectoryElementEntity::getType,
            Collectors.mapping(DirectoryElementEntity::getId, Collectors.toList())));
    }

    public ElementAttributes getElement(UUID elementUuid) {
        return toElementAttributes(getDirectoryElementEntity(elementUuid));
    }

    @Transactional(readOnly = true)
    public ElementAttributes getElementWithReferences(UUID elementUuid) {
        return toElementAttributesWithReferences(getDirectoryElementEntity(elementUuid));
    }

    private DirectoryElementEntity getDirectoryElementEntity(UUID elementUuid) {
        return repositoryService.getElementEntity(elementUuid).orElseThrow(() -> DirectoryException.createElementNotFound(ELEMENT, elementUuid));
    }

    public UUID getDirectoryUuid(String directoryName, UUID parentDirectoryUuid) {
        List<DirectoryElementEntity> directories;
        //If parentDirectoryUuid is null we search for a rootDirectory
        if (parentDirectoryUuid == null) {
            directories = repositoryService.findRootDirectoriesByName(directoryName);
        } else {
            directories = repositoryService.findDirectoriesByNameAndParentId(directoryName, parentDirectoryUuid);
        }
        if (!directories.isEmpty()) {
            return directories.getFirst().getId();
        }
        return null;
    }

    public List<ElementAttributes> getElements(List<UUID> ids, boolean strictMode, List<String> types, String userId) {
        List<DirectoryElementEntity> elementEntities = repositoryService.findAllByIdIn(ids);

        //if the user is not an admin we filter out elements he doesn't have the permission on
        if (!roleService.isUserExploreAdmin()) {
            elementEntities = elementEntities.stream().filter(directoryElementEntity ->
                permissionService.hasReadPermissions(userId, List.of(directoryElementEntity.getId()))
            ).toList();
        }

        if (strictMode && elementEntities.size() != ids.stream().distinct().count()) {
            throw DirectoryException.of(DIRECTORY_SOME_ELEMENTS_ARE_MISSING, "Some requested elements are missing");
        }

        Map<UUID, Long> subElementsCount = getSubDirectoriesCounts(elementEntities.stream().map(DirectoryElementEntity::getId).toList(), types, userId);

        return elementEntities.stream()
            .map(attribute -> toElementAttributes(attribute, subElementsCount.getOrDefault(attribute.getId(), 0L)))
            .toList();
    }

    public int getCasesCount(String userId) {
        return directoryElementRepository.getCasesCountByOwner(userId);
    }

    public void notify(@NonNull String notificationName, @NonNull UUID elementUuid, @NonNull String userId) {
        NotificationType notification = NotificationType.valueOf(notificationName.toUpperCase());

        if (notification == NotificationType.UPDATE_DIRECTORY) {
            DirectoryElementEntity element = getDirectoryElementEntity(elementUuid);
            notifyDirectoryHasChanged(new DirectoryUpdateInfos().elementUpdated(element), element.getName(), userId);
        } else {
            throw new IllegalArgumentException(String.format("The notification type '%s' is unknown", notification.name()));
        }
    }

    private String nameCandidate(String elementName, int n) {
        return elementName + '(' + n + ')';
    }

    public String getDuplicateNameCandidate(UUID directoryUuid, String elementName, String elementType, String userId) {
        if (!repositoryService.canRead(directoryUuid, userId)) {
            throw DirectoryException.of(DIRECTORY_PERMISSION_DENIED, "User '%s' cannot access directory '%s'", userId, directoryUuid);
        }
        var idLikes = new HashSet<>(repositoryService.getNameByTypeAndParentIdAndNameStartWith(elementType, directoryUuid, elementName));
        if (!idLikes.contains(elementName)) {
            return elementName;
        }
        int i = 1;
        while (idLikes.contains(nameCandidate(elementName, i))) {
            ++i;
        }
        return nameCandidate(elementName, i);
    }

    public Page<DirectoryElementInfos> searchElements(@NonNull String userInput, String directoryUuid) {
        Pageable pageRequest = PageRequest.of(0, ES_PAGE_MAX_SIZE);
        return directoryElementInfosService.searchElements(userInput, directoryUuid, pageRequest);
    }

    public UUID getDirectoryUuidFromPath(List<String> directoryPath) {
        UUID parentDirectoryUuid = null;

        for (String s : directoryPath) {
            UUID currentDirectoryUuid = getDirectoryUuid(s, parentDirectoryUuid);
            if (currentDirectoryUuid == null) {
                throw DirectoryException.of(DIRECTORY_ELEMENT_NOT_FOUND, "Directory '%s' not found in path", s);
            } else {
                parentDirectoryUuid = currentDirectoryUuid;
            }
        }
        return parentDirectoryUuid;
    }

    // A directory which gained or lost a subdirectory was itself updated: its subdirectories count is one of its attributes
    private DirectoryUpdateInfos subdirectoriesUpdated(DirectoryUpdateInfos updateInfos, UUID directoryUuid) {
        return updateInfos.elementUpdated(directoryUuid, repositoryService.getParentUuid(directoryUuid));
    }

    private static List<String> elementNames(String elementName) {
        return elementName != null ? List.of(elementName) : null;
    }

    private void notifyDirectoryHasChanged(DirectoryUpdateInfos updateInfos, String elementName, String userId) {
        notifyDirectoryHasChanged(updateInfos, elementNames(elementName), userId, null, false);
    }

    private void notifyDirectoryHasChanged(DirectoryUpdateInfos updateInfos, List<String> elementNames, String userId, String error, boolean isDirectoryMoving) {
        notificationService.emitDirectoryChanged(updateInfos, elementNames, userId, error, isDirectoryMoving);
    }

    /**
     * Retrieves the permission settings for a directory, organized by permission type.
     * Returns exactly one PermissionDTO for each permission type (READ, WRITE, MANAGE).
     *
     * @param directoryUuid The UUID of the directory
     * @param userId        The ID of the user requesting the permissions
     * @return A list of exactly three permission DTOs (READ, WRITE, MANAGE)
     * @throws DirectoryException if the user doesn't have access or the directory doesn't exist
     */
    public List<PermissionDTO> getDirectoryPermissions(UUID directoryUuid, String userId) {
        assertDirectoryExist(directoryUuid);
        permissionService.validateReadAccess(directoryUuid, userId);
        return permissionService.getDirectoryPermissions(directoryUuid);
    }

    private void validatePermissionUpdateAccess(UUID directoryUuid, String userId) {
        permissionService.validatePermissionUpdateAccess(directoryUuid, userId);
    }

    @Transactional
    public void setDirectoryPermissions(UUID directoryUuid, List<PermissionDTO> permissions, String userId) {
        assertDirectoryExist(directoryUuid);
        validatePermissionUpdateAccess(directoryUuid, userId);

        String owner = getElement(directoryUuid).getOwner();
        permissionService.updateDirectoryPermissions(directoryUuid, permissions, owner);
        // the directory itself changed: if read permission is removed, it should be hidden from not permitted users
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos()
            .elementUpdated(getDirectoryElementEntity(directoryUuid))
            .contentUpdated(directoryUuid);
        notifyDirectoryHasChanged(updateInfos, null, userId);
    }

    @Transactional
    public void updateElementsStatus(List<UUID> elementsUuids, DirectoryElementStatus status, String userId) {
        if (elementsUuids == null || elementsUuids.isEmpty()) {
            return;
        }
        List<DirectoryElementEntity> requestedElements = repositoryService.findAllByIdIn(elementsUuids);
        List<UUID> directoryIds = requestedElements.stream()
                .filter(element -> DIRECTORY.equals(element.getType()))
                .map(DirectoryElementEntity::getId)
                .toList();

        List<DirectoryElementEntity> descendants = repositoryService.findAllDescendants(directoryIds);
        List<UUID> allAffectedIds = Stream.concat(elementsUuids.stream(), descendants.stream().map(DirectoryElementEntity::getId))
                .distinct()
                .toList();

        directoryElementRepository.updateStatus(allAffectedIds, status);
        if (requestedElements.isEmpty()) {
            return;
        }
        // the updated elements are listed in their parent's content (or the roots list), their descendants in their directories
        DirectoryUpdateInfos updateInfos = new DirectoryUpdateInfos();
        requestedElements.forEach(updateInfos::elementUpdated);
        Stream.concat(requestedElements.stream(), descendants.stream())
                .filter(element -> DIRECTORY.equals(element.getType()))
                .forEach(directory -> updateInfos.contentUpdated(directory.getId()));
        notifyDirectoryHasChanged(updateInfos, null, userId);
    }
}
