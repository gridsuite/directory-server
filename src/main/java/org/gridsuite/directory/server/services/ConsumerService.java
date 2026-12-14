/**
 * Copyright (c) 2022, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package org.gridsuite.directory.server.services;

/**
 * @author Kevin Le Saulnier <kevin.lesaulnier at rte-france.com>
 */

import org.gridsuite.directory.server.DirectoryService;
import org.gridsuite.directory.server.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

import static org.gridsuite.directory.server.NotificationService.*;

@Service
public class ConsumerService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConsumerService.class);

    private static final String CATEGORY_BROKER_INPUT = ConsumerService.class.getName() + ".input-broker-messages";

    public static final String HEADER_UPDATE_TYPE = "updateType";
    public static final String HEADER_ELEMENT_UUID = "elementUuid";
    public static final String UPDATE_TYPE_STUDY_CREATION_FINISHED = "studyCreationFinished";
    public static final String HEADER_STUDY_UUID = "studyUuid";
    public static final String HEADER_MODIFIED_BY = "modifiedBy";
    public static final String HEADER_MODIFICATION_DATE = "modificationDate";
    // header set by the rabbit binder on dead-lettered messages, carrying the consumer exception message
    public static final String HEADER_ERROR_MESSAGE = "x-exception-message";

    DirectoryService directoryService;
    private final NotificationService notificationService;

    @Autowired
    public ConsumerService(DirectoryService directoryService, NotificationService notificationService) {
        this.directoryService = directoryService;
        this.notificationService = notificationService;
    }

    @Bean
    public Consumer<Message<String>> consumeElementUpdate() {
        return message -> {
            String elementUpdatedUuidStr = message.getHeaders().get(HEADER_ELEMENT_UUID, String.class);
            String modifiedBy = message.getHeaders().get(HEADER_MODIFIED_BY, String.class);
            boolean onlyMetadata = false;
            if (message.getHeaders().containsKey(HEADER_ONLY_METADATA)) {
                onlyMetadata = Boolean.TRUE.equals(message.getHeaders().get(HEADER_ONLY_METADATA, Boolean.class));
            }
            Instant modificationDate = null;
            if (message.getHeaders().containsKey(HEADER_MODIFICATION_DATE)) {
                String modificationDateStr = message.getHeaders().get(HEADER_MODIFICATION_DATE, String.class);
                if (modificationDateStr != null) {
                    modificationDate = Instant.parse(modificationDateStr);
                }
            }

            UUID elementUpdatedUuid = UUID.fromString(elementUpdatedUuidStr);

            directoryService.elementUpdatedNotification(elementUpdatedUuid, modificationDate, modifiedBy, onlyMetadata);
        };
    }

    //TODO: this consumer is the kept here at the moment, but it will be moved to explore server later on
    @Bean
    public Consumer<Message<String>> consumeStudyUpdate() {
        LOGGER.info(CATEGORY_BROKER_INPUT);
        return message -> {
            String studyUuidHeader = message.getHeaders().get(HEADER_STUDY_UUID, String.class);
            String error = message.getHeaders().get(HEADER_ERROR, String.class);
            String userId = message.getHeaders().get(HEADER_USER_ID, String.class);
            String updateType = message.getHeaders().get(HEADER_UPDATE_TYPE, String.class);
            // UPDATE_TYPE_STUDY_CREATION_FINISHED is the update type used when study insertion or duplication is finished, and when a study import fails
            if (UPDATE_TYPE_STUDY_CREATION_FINISHED.equals(updateType) && studyUuidHeader != null) {
                directoryService.studyCreatedNotification(UUID.fromString(studyUuidHeader), error, userId);
            }
        };
    }

    @Bean
    public Consumer<Message<String>> consumeCaseExportFinished() {
        return this::consumeCaseExportFinished;
    }

    @Bean
    public Consumer<Message<String>> consumeCaseExportFailed() {
        return this::consumeCaseExportFailed;
    }

    public void consumeCaseExportFinished(Message<String> msg) {
        emitCaseExportResult(msg, null);
    }

    public void consumeCaseExportFailed(Message<String> msg) {
        // String longer than 1024 bytes are converted to com.rabbitmq.client.LongString (https://docs.spring.io/spring-amqp/docs/3.0.0/reference/html/#message-properties-converters)
        String errorMessage = Objects.toString(msg.getHeaders().get(HEADER_ERROR_MESSAGE), "Case export failed");
        emitCaseExportResult(msg, errorMessage);
    }

    private void emitCaseExportResult(Message<String> msg, String errorMessage) {
        String userId = msg.getHeaders().get(HEADER_USER_ID, String.class);
        String exportUuidStr = msg.getHeaders().get(HEADER_EXPORT_UUID, String.class);
        UUID exportUuid = exportUuidStr != null ? UUID.fromString(exportUuidStr) : null;
        notificationService.emitCaseExportFinished(userId, exportUuid, errorMessage);
    }
}
