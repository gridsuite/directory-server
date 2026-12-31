/**
 * Copyright (c) 2022, All partners of the iTesla project (http://www.itesla-project.eu/consortium)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.SneakyThrows;
import org.gridsuite.directory.server.dto.DirectoryInfos;
import org.gridsuite.directory.server.dto.ReferenceAttributes;
import org.gridsuite.directory.server.dto.elasticsearch.ElementIndexationInfos;
import org.gridsuite.directory.server.dto.elasticsearch.IndexationAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.integration.support.MessageBuilder;
import org.springframework.lang.Nullable;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 *
 * @author Chamseddine Benhamed <chamseddine.benhamed at rte-france.com>
 */

// Today we don't send notification inside @Transactional block. If this behavior change, we must make sure
// that notification is sent only when all the work inside @Transactional method is done
@Service
public class NotificationService {
    public static final String HEADER_USER_ID = "userId";
    public static final String HEADER_UPDATE_TYPE = "updateType";
    public static final String UPDATE_TYPE_DIRECTORIES = "directories";
    public static final String HEADER_DIRECTORIES_INFOS = "directoriesInfos";
    public static final String HEADER_IS_PUBLIC_DIRECTORY = "isPublicDirectory";
    public static final String HEADER_ERROR = "error";
    public static final String HEADER_NOTIFICATION_TYPE = "notificationType";
    public static final String HEADER_ELEMENT_NAMES = "elementNames";
    public static final String HEADER_ELEMENT_UUID = "elementUuid";
    public static final String HEADER_IS_DIRECTORY_MOVING = "isDirectoryMoving";
    public static final String UPDATE_TYPE_ELEMENT_DELETE = "deleteElement";
    public static final String HEADER_ONLY_METADATA = "onlyMetadata";
    public static final String HEADER_EXPORT_UUID = "exportUuid";
    public static final String HEADER_INDEXATION_ACTION = "action";
    public static final String CASE_EXPORT_FINISHED = "caseExportFinished";
    private static final String CATEGORY_BROKER_OUTPUT = DirectoryService.class.getName() + ".output-broker-messages";
    private static final Logger MESSAGE_OUTPUT_LOGGER = LoggerFactory.getLogger(CATEGORY_BROKER_OUTPUT);

    private StreamBridge directoryUpdatePublisher;

    protected ObjectMapper mapper;

    public NotificationService(StreamBridge directoryUpdatePublisher, ObjectMapper mapper) {
        this.directoryUpdatePublisher = directoryUpdatePublisher;
        this.mapper = mapper;
    }

    private void sendUpdateMessage(Message<String> message) {
        MESSAGE_OUTPUT_LOGGER.debug("Sending message : {}", message);
        directoryUpdatePublisher.send("publishDirectoryUpdate-out-0", message);
    }

    public void emitElementsIndexation(List<ElementIndexationInfos> indexationInfos, IndexationAction action) {
        Message<List<ElementIndexationInfos>> message = MessageBuilder.withPayload(indexationInfos).setHeader(HEADER_INDEXATION_ACTION, action).build();
        MESSAGE_OUTPUT_LOGGER.debug("Sending indexation message : {} elements, {} action", indexationInfos.size(), action);
        directoryUpdatePublisher.send("publishElementsIndexation-out-0", message);
    }

    private void sendSharedElementUpdateMessage(Message<Map<ReferenceAttributes.ReferenceType, List<ReferenceAttributes>>> message) {
        MESSAGE_OUTPUT_LOGGER.debug("Sending message : {}", message);
        directoryUpdatePublisher.send("publishElementSharedUpdate-out-0", message);
    }

    public void emitDirectoryChanged(UUID directoryUuid, String elementName, String userId, String error, boolean isRoot, NotificationType notificationType) {
        emitDirectoryChanged(List.of(new DirectoryInfos(directoryUuid, isRoot)), List.of(elementName), userId, error, false, notificationType);
    }

    @SneakyThrows
    public void emitDirectoryChanged(List<DirectoryInfos> directoryInfos, List<String> elementNames, String userId, String error, boolean isDirectoryMoving, NotificationType notificationType) {

        MessageBuilder<String> messageBuilder = MessageBuilder.withPayload("")
                .setHeader(HEADER_USER_ID, userId)
                .setHeader(HEADER_DIRECTORIES_INFOS, mapper.writeValueAsString(directoryInfos)) // exception could be thrown here
                .setHeader(HEADER_IS_PUBLIC_DIRECTORY, true) // null may only come from borked REST request
                .setHeader(HEADER_NOTIFICATION_TYPE, notificationType)
                .setHeader(HEADER_UPDATE_TYPE, UPDATE_TYPE_DIRECTORIES)
                .setHeader(HEADER_IS_DIRECTORY_MOVING, isDirectoryMoving)
                .setHeader(HEADER_ERROR, error);
        if (elementNames != null) {
            messageBuilder.setHeader(HEADER_ELEMENT_NAMES, elementNames);
        }
        sendUpdateMessage(messageBuilder.build());
    }

    public void emitDeletedElement(UUID elementUuid, String userId) {
        MessageBuilder<String> messageBuilder = MessageBuilder.withPayload("")
                .setHeader(HEADER_USER_ID, userId)
                .setHeader(HEADER_ELEMENT_UUID, elementUuid)
                .setHeader(HEADER_UPDATE_TYPE, UPDATE_TYPE_ELEMENT_DELETE);
        sendUpdateMessage(messageBuilder.build());
    }

    public void emitCaseExportFinished(String userId, UUID exportUuid, @Nullable String error) {
        MessageBuilder<String> messageBuilder = MessageBuilder.withPayload("")
                .setHeader(HEADER_USER_ID, userId)
                .setHeader(HEADER_EXPORT_UUID, exportUuid)
                .setHeader(HEADER_ERROR, error)
                .setHeader(HEADER_NOTIFICATION_TYPE, CASE_EXPORT_FINISHED)
                .setHeader(HEADER_UPDATE_TYPE, UPDATE_TYPE_DIRECTORIES);
        sendUpdateMessage(messageBuilder.build());
    }

    /**
     * @param referencesByType directory references pointing at {@code elementUuid}, grouped by type - notably
     *                       STUDY_NODE (study nodes directly invalidated) and NETWORK_MODIFICATION (composite
     *                       modifications directory-server has no visibility on; study-server has to resolve
     *                       which nodes ultimately contain them)
     */
    public void emitSharedElementChanged(UUID elementUuid, Map<ReferenceAttributes.ReferenceType, List<ReferenceAttributes>> referencesByType, Boolean onlyMetadata, String userId) {
        MessageBuilder<Map<ReferenceAttributes.ReferenceType, List<ReferenceAttributes>>> messageBuilder = MessageBuilder.withPayload(referencesByType)
            .setHeader(HEADER_USER_ID, userId)
            .setHeader(HEADER_ELEMENT_UUID, elementUuid)
            .setHeader(HEADER_ONLY_METADATA, onlyMetadata)
            .setHeader(HEADER_NOTIFICATION_TYPE, NotificationType.UPDATE_SHARED_ELEMENT);
        sendSharedElementUpdateMessage(messageBuilder.build());
    }
}
