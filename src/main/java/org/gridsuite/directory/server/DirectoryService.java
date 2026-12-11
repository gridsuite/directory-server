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
            deleteElementWithNotif(studyUuid, userId);
        } else {
            elementEntity.setStatus(CREATED);
        }
        // At study creation, if the corresponding element doesn't exist here yet and doesn't have parent
        // then avoid sending a notification with parentUuid=null and isRoot=true
        if (parentUuid != null) {
            notifyDirectoryHasChanged(parentUuid, userId, elementEntity.getName(), errorMessage);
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
        notifyDirectoryHasChanged(parentDirectoryUuid, userId, elementEntity.getName());
        if (DIRECTORY.equals(elementAttributes.getType())) {
            notifySubdirectoriesHaveChanged(parentDirectoryUuid, userId);
        }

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
        notifyDirectoryHasChanged(parentDirectoryUuid, userId, elementEntity.getName());
        if (DIRECTORY.equals(elementType)) {
            notifySubdirectoriesHaveChanged(parentDirectoryUuid, userId);
        }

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
        // here we know a root directory has no parent
        notificationService.emitDirectoryChanged(
            elementUuid,
            elementAttributes.getElementName(),
            userId,
            null,
            true,
            NotificationType.ADD_DIRECTORY
        );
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

        notifyElementHasChanged(elementEntity, userId);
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
        notifyElementHasChanged(directoryElementEntity, userId);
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
        notifyElementHasChanged(directoryElementEntity, userId);
    }

    @Transactional
    public void deleteElementReferences(UUID elementUuid, List<UUID> referenceUuids, String userId) {
        DirectoryElementEntity directoryElementEntity = getDirectoryElementEntity(elementUuid);
        referenceUuids.forEach(directoryElementEntity::removeReference);
        notifyElementHasChanged(directoryElementEntity, userId);
    }

    @Transactional
    public void elementUpdatedNotification(UUID elementUuid, Instant lastModificationDate, String lastModifiedBy, boolean onlyMetadata) {
        DirectoryElementEntity elementToUpdate = getDirectoryElementEntity(elementUuid);
        if (onlyMetadata) {
            notifyElementHasChanged(elementToUpdate, lastModifiedBy);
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

    private record MovedElement(UUID elementUuid, UUID parentDirectoryUuid, String elementName, boolean isDirectory, boolean isRoot) { }

    @Transactional
    public void moveElementsDirectory(List<UUID> elementsUuids, UUID newDirectoryUuid, String userId) {
        validateNewDirectory(newDirectoryUuid);

        List<MovedElement> movedElements = elementsUuids.stream()
                .map(uuid -> moveElementDirectory(getDirectoryElementEntity(uuid), newDirectoryUuid, userId))
                .filter(Objects::nonNull)
                .toList();

        Map<UUID, List<String>> movedElementsByParentDirectoryUuid = new HashMap<>();
        movedElements.forEach(e ->
                movedElementsByParentDirectoryUuid
                        .computeIfAbsent(e.parentDirectoryUuid, k -> new ArrayList<>())
                        .add(e.elementName())
        );

        movedElementsByParentDirectoryUuid.forEach((key, names) -> {
            boolean isDirectory = false;
            boolean isRoot = false;
            for (MovedElement e : movedElements) {
                isDirectory |= e.isDirectory();
                isRoot |= e.isRoot();
                if (isDirectory && isRoot) {
                    break;
                }
            }
            notifyDirectoryHasChanged(key, newDirectoryUuid, movedElementsByParentDirectoryUuid.get(key), userId, isDirectory, isRoot);
        });

        // a moved root directory is no longer a root: the roots list changed
        movedElements.stream()
            .filter(e -> e.isDirectory() && e.parentDirectoryUuid() == null)
            .forEach(e -> notifyRootDirectoryUpdated(e.elementUuid(), userId, e.elementName()));

        List<MovedElement> movedDirectories = movedElements.stream().filter(MovedElement::isDirectory).toList();
        if (!movedDirectories.isEmpty()) {
            Stream.concat(movedDirectories.stream().map(MovedElement::parentDirectoryUuid).filter(Objects::nonNull), Stream.of(newDirectoryUuid))
                .distinct()
                .forEach(directoryUuid -> notifySubdirectoriesHaveChanged(directoryUuid, userId));
        }
    }

    private MovedElement moveElementDirectory(DirectoryElementEntity element, UUID newDirectoryUuid, String userId) {

        if (Objects.equals(element.getParentId(), newDirectoryUuid)) { // Same directory ?
            return null;
        }

        UUID oldParentDirectoryUuid = element.getParentId();
        Optional<DirectoryElementEntity> oldDirectoryEntity = oldParentDirectoryUuid != null ? repositoryService.getElementEntity(oldParentDirectoryUuid) : Optional.empty();
        boolean isDirectory = DIRECTORY.equals(element.getType());
        boolean isRoot = isDirectory ? oldParentDirectoryUuid == null : oldDirectoryEntity.isEmpty() || oldDirectoryEntity.get().getParentId() == null;
        List<DirectoryElementEntity> descendents = isDirectory ? repositoryService.findAllDescendants(element.getId()).stream().toList() : List.of();

        // validate move elements
        validateElementForMove(element, newDirectoryUuid, descendents.stream().map(DirectoryElementEntity::getId).collect(Collectors.toSet()), userId);

        // we update the parent of the moving element
        updateElementParentDirectory(element, newDirectoryUuid);

        // reindex descendents
        repositoryService.reindexElements(descendents);

        //Add to notification map
        return new MovedElement(element.getId(), oldParentDirectoryUuid, element.getName(), isDirectory, isRoot);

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
        if (parentUuid == null) {
            // We can't notify to update the parent directory of a deleted root directory
            // Then we send a specific notification
            notifyRootDirectoryDeleted(elementUuid, userId, elementAttributes.getElementName());
        } else {
            notifyDirectoryHasChanged(parentUuid, userId, elementAttributes.getElementName());
            if (DIRECTORY.equals(elementAttributes.getType())) {
                notifySubdirectoriesHaveChanged(parentUuid, userId);
            }
        }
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
        notifyDirectoryHasChanged(parentDirectoryUuid, userId);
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
            notifyElementHasChanged(getDirectoryElementEntity(elementUuid), userId);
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

    // An element changed: its parent directory content changed (UPDATE_DIRECTORY).
    // A root directory has no parent: the root itself is notified (UPDATE_ROOT_DIRECTORY), as the roots list changed.
    private void notifyElementHasChanged(DirectoryElementEntity element, String userId) {
        if (element.getParentId() == null) {
            notifyRootDirectoryUpdated(element.getId(), userId, element.getName());
        } else {
            notifyDirectoryHasChanged(element.getParentId(), userId, element.getName());
        }
    }

    // A directory gained or lost a subdirectory: its subdirectories count, one of its own attributes, changed.
    private void notifySubdirectoriesHaveChanged(UUID directoryUuid, String userId) {
        notifyElementHasChanged(getDirectoryElementEntity(directoryUuid), userId);
    }

    private void notifyRootDirectoryUpdated(UUID rootDirectoryUuid, String userId, String elementName) {
        notificationService.emitDirectoryChanged(rootDirectoryUuid, elementName, userId, null, true, NotificationType.UPDATE_ROOT_DIRECTORY);
    }

    // Everytime we make a change inside a directory, we must send a notification
    // to tell the directory has changed, please update its metadata and content data (UPDATE_DIRECTORY)
    // Note: for a root directory without parent directory, if one of its metadata changes (name,...)
    // then we send a notification on this directory
    private void notifyDirectoryHasChanged(UUID directoryUuid, String userId) {
        Objects.requireNonNull(directoryUuid);
        notifyDirectoryHasChanged(directoryUuid, userId, null, null, false);
    }

    private void notifyDirectoryHasChanged(UUID directoryUuid, String userId, String elementName) {
        notifyDirectoryHasChanged(directoryUuid, userId, elementName, false);
    }

    private void notifyDirectoryHasChanged(UUID directoryUuid, String userId, String elementName, boolean isDirectoryMoving) {
        Objects.requireNonNull(directoryUuid);
        notifyDirectoryHasChanged(directoryUuid, userId, elementName, null, isDirectoryMoving);
    }

    private void notifyDirectoryHasChanged(UUID oldDirectoryUuid, UUID newDirectoryUuid, List<String> elements, String userId,
                                           boolean isDirectoryMoving, boolean isOldRoot) {
        Objects.requireNonNull(newDirectoryUuid);
        notificationService.emitDirectoryChanged(List.of(new DirectoryInfos(oldDirectoryUuid, isOldRoot),
                new DirectoryInfos(newDirectoryUuid, repositoryService.isRootDirectory(newDirectoryUuid))),
            elements,
            userId,
            null,
            isDirectoryMoving,
            NotificationType.UPDATE_DIRECTORY
        );
    }

    private void notifyDirectoryHasChanged(UUID directoryUuid, String userId, String elementName, String error) {
        notifyDirectoryHasChanged(directoryUuid, userId, elementName, error, false);
    }

    private void notifyDirectoryHasChanged(UUID directoryUuid, String userId, String elementName, String error, boolean isDirectoryMoving) {
        Objects.requireNonNull(directoryUuid);
        notificationService.emitDirectoryChanged(
            List.of(new DirectoryInfos(directoryUuid, repositoryService.isRootDirectory(directoryUuid))),
            elementName != null ? List.of(elementName) : null,
            userId,
            error,
            isDirectoryMoving,
            NotificationType.UPDATE_DIRECTORY
        );
    }

    // Root directories don't have parent directories. Then if on is deleted, we must send a specific notification
    private void notifyRootDirectoryDeleted(UUID rootDirectoryUuid, String userId, String elementName) {
        Objects.requireNonNull(rootDirectoryUuid);
        notifyRootDirectoryDeleted(rootDirectoryUuid, userId, elementName, false);
    }

    private void notifyRootDirectoryDeleted(UUID rootDirectoryUuid, String userId, String elementName, boolean isDirectoryMoving) {
        Objects.requireNonNull(rootDirectoryUuid);
        notifyRootDirectoryDeleted(rootDirectoryUuid, userId, elementName, null, isDirectoryMoving);
    }

    private void notifyRootDirectoryDeleted(UUID rootDirectoryUuid, String userId, String elementName, String error, boolean isDirectoryMoving) {
        Objects.requireNonNull(rootDirectoryUuid);
        notificationService.emitDirectoryChanged(
            List.of(new DirectoryInfos(rootDirectoryUuid, true)),
            List.of(elementName),
            userId,
            error,
            isDirectoryMoving,
            NotificationType.DELETE_DIRECTORY
        );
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
        // the directory is notified as a changed element (through its parent, or itself if it's a root),
        // because if read permission is removed, it should be hidden from not permitted users
        notifyElementHasChanged(getDirectoryElementEntity(directoryUuid), userId);
        notifyDirectoryHasChanged(directoryUuid, userId);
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

        List<UUID> descendantIds = repositoryService.findAllDescendants(directoryIds).stream()
                .map(DirectoryElementEntity::getId)
                .toList();
        List<UUID> allAffectedIds = Stream.concat(elementsUuids.stream(), descendantIds.stream())
                .distinct()
                .toList();

        directoryElementRepository.updateStatus(allAffectedIds, status);
        Set<UUID> directoriesToNotify = requestedElements.stream()
                .map(element -> DIRECTORY.equals(element.getType()) ? element.getId() : element.getParentId())
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        directoriesToNotify.forEach(uuid -> notifyDirectoryHasChanged(uuid, userId));
    }
}
