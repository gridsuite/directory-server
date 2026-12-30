/**
 * Copyright (c) 2025, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.services;

import lombok.Setter;
import org.gridsuite.directory.server.dto.UserGroupDTO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.Objects;

import static org.gridsuite.directory.server.NotificationService.HEADER_USER_ID;

/**
 * @author Abdelsalem Hedhili <abdelsalem.hedhili at rte-france.com>
 */
@Service
public class UserAdminService {

    private static final String USER_ADMIN_API_VERSION = "v1";
    private static final String GET_USER_GROUPS_URI = "/users/{sub}/groups";
    private static final String DELIMITER = "/";
    private final RestClient restClient;
    @Setter
    private String userAdminServerBaseUri;

    @Autowired
    public UserAdminService(RestClient restClient, @Value("${gridsuite.services.user-admin-server.base-uri:http://user-admin-server/}") String userAdminServerBaseUri) {
        this.userAdminServerBaseUri = userAdminServerBaseUri;
        this.restClient = restClient;
    }

    public List<UserGroupDTO> getUserGroups(String sub) {
        String path = UriComponentsBuilder.fromPath(DELIMITER + USER_ADMIN_API_VERSION + GET_USER_GROUPS_URI)
                .buildAndExpand(sub).toUriString();
        try {
            return List.of(Objects.requireNonNull(restClient.get().uri(userAdminServerBaseUri + path).header(HEADER_USER_ID, sub).retrieve().toEntity(UserGroupDTO[].class).getBody()));
        } catch (HttpStatusCodeException e) {
            return List.of();
        }
    }
}
