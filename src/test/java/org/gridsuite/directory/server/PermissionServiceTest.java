/*
  Copyright (c) 2025, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.powsybl.ws.commons.error.PowsyblWsProblemDetail;
import com.vladmihalcea.sql.SQLStatementCountValidator;
import okhttp3.HttpUrl;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.gridsuite.directory.server.dto.ElementAttributes;
import org.gridsuite.directory.server.dto.PermissionDTO;
import org.gridsuite.directory.server.dto.PermissionType;
import org.gridsuite.directory.server.dto.RootDirectoryAttributes;
import org.gridsuite.directory.server.error.DirectoryBusinessErrorCode;
import org.gridsuite.directory.server.repository.DirectoryElementRepository;
import org.gridsuite.directory.server.repository.PermissionEntity;
import org.gridsuite.directory.server.repository.PermissionRepository;
import org.gridsuite.directory.server.services.UserAdminService;
import org.gridsuite.directory.server.utils.MatcherJson;
import org.gridsuite.directory.server.utils.elasticsearch.DisableElasticsearch;
import org.hamcrest.core.IsEqual;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.cloud.stream.binder.test.TestChannelBinderConfiguration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.*;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gridsuite.directory.server.DirectoryService.DIRECTORY;
import static org.gridsuite.directory.server.dto.PermissionType.MANAGE;
import static org.gridsuite.directory.server.dto.PermissionType.READ;
import static org.gridsuite.directory.server.dto.PermissionType.WRITE;
import static org.gridsuite.directory.server.services.PermissionService.ALL_USERS;
import static org.gridsuite.directory.server.utils.DatabaseQueryUtils.assertRequestsCount;
import static org.gridsuite.directory.server.utils.DirectoryTestUtils.jsonResponse;
import static org.gridsuite.directory.server.utils.DirectoryTestUtils.toElementAttributes;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author Slimane Amar <slimane.amar at rte-france.com>
 */

@AutoConfigureMockMvc
@SpringBootTest
@DisableElasticsearch
@ContextConfiguration(classes = {DirectoryApplication.class, TestChannelBinderConfiguration.class})
class PermissionServiceTest {
    static final String TYPE_01 = "TYPE_01";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    private DirectoryElementRepository directoryElementRepository;

    @Autowired
    private DirectoryService directoryService;

    @Autowired
    private PermissionRepository permissionRepository;

    @Autowired
    private UserAdminService userAdminService;

    MockWebServer server;

    static final String ADMIN_USER = "ADMIN_USER";
    static final String ADMIN_ROLE = "ADMIN_EXPLORE";
    private static final String USER_ONE = "USER_ONE";
    private static final String USER_TWO = "USER_TWO";
    private static final String USER_ROLE = "USER_ROLE";
    private static final UUID GROUP_ONE_ID = UUID.randomUUID();
    private static final UUID GROUP_TWO_ID = UUID.randomUUID();

    private static final String PERMISSIONS_API_PATH = "/v1/directories/{directoryUuid}/permissions";
    private static final String GROUPS_SUFFIX = "/groups";
    private static final String USER_ID_HEADER = "userId";
    private static final String USER_ROLES_HEADER = "roles";

    private String userOneGroupsJson;
    private String userTwoGroupsJson;
    private static final String EMPTY_GROUPS_JSON = "[]";

    @BeforeEach
    void setup() throws Exception {
        initializeGroupsJson();

        setupMockWebServer();

        cleanDatabase();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.shutdown();
        }
    }

    private void initializeGroupsJson() throws Exception {
        userOneGroupsJson = objectMapper.writeValueAsString(List.of(
            Map.of(
                "id", GROUP_ONE_ID.toString(),
                "name", "Group One",
                "users", List.of(USER_ONE)
            )
        ));

        userTwoGroupsJson = objectMapper.writeValueAsString(List.of(
            Map.of(
                "id", GROUP_TWO_ID.toString(),
                "name", "Group Two",
                "users", List.of(USER_TWO)
            )
        ));
    }

    private void setupMockWebServer() {
        server = new MockWebServer();
        HttpUrl baseHttpUrl = server.url("");
        String baseUrl = baseHttpUrl.toString().substring(0, baseHttpUrl.toString().length() - 1);

        userAdminService.setUserAdminServerBaseUri(baseUrl);

        // Set up the dispatcher to handle all requests
        final Dispatcher dispatcher = new Dispatcher() {
            @NotNull
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = Objects.requireNonNull(request.getPath());
                String method = request.getMethod();

                if ("GET".equals(method) && path.endsWith(GROUPS_SUFFIX)) {
                    if (path.contains("/" + USER_ONE + "/")) {
                        return jsonResponse(HttpStatus.OK, userOneGroupsJson);
                    } else if (path.contains("/" + USER_TWO + "/")) {
                        return jsonResponse(HttpStatus.OK, userTwoGroupsJson);
                    } else {
                        return jsonResponse(HttpStatus.OK, EMPTY_GROUPS_JSON);
                    }
                }

                return new MockResponse().setResponseCode(HttpStatus.I_AM_A_TEAPOT.value());
            }
        };
        server.setDispatcher(dispatcher);
    }

    private void cleanDatabase() {
        directoryElementRepository.deleteAll();
        permissionRepository.deleteAll();
    }

    @Test
    void testRootDirectories() throws Exception {
        String user1 = "user1";
        String user2 = "user2";
        String user3 = "user3";
        checkRootDirectories(user1, List.of());
        checkRootDirectories(user2, List.of());
        checkRootDirectories(user3, List.of());

        // Insert a root directory for user1
        UUID rootUuid1 = insertRootDirectory(user1, "root1");

        // Insert a root directory for user2
        UUID rootUuid2 = insertRootDirectory(user2, "root2");

        // Insert a root directory for user3
        UUID rootUuid3 = insertRootDirectory(user3, "root3");

        // For each element creation we should have 2 entries in DB, 1 for the creator and one for all users "ALL_USERS"
        // Check that permissions are set to read/write for all users and manage for the creator
        ArrayList<PermissionEntity> expectedPermissions = new ArrayList<>();
        expectedPermissions.add(new PermissionEntity(rootUuid1, user1, "", true, true, true));
        expectedPermissions.add(new PermissionEntity(rootUuid1, ALL_USERS, "", true, true, false));
        expectedPermissions.add(new PermissionEntity(rootUuid2, user2, "", true, true, true));
        expectedPermissions.add(new PermissionEntity(rootUuid2, ALL_USERS, "", true, true, false));
        expectedPermissions.add(new PermissionEntity(rootUuid3, user3, "", true, true, true));
        expectedPermissions.add(new PermissionEntity(rootUuid3, ALL_USERS, "", true, true, false));
        List<PermissionEntity> permissions = permissionRepository.findAll();
        assertEquals(6, permissions.size());
        assertTrue(permissions.containsAll(expectedPermissions));

        // Test with empty list
        controlElementsAccess("user", List.of(), null, READ, HttpStatus.OK);

        // All users have read and write permission for all root directories by default.
        // Only manage permission is restricted to the creator.

        // Check READ access OK for all users on all root directories
        controlElementsAccess("user", List.of(rootUuid1, rootUuid2, rootUuid3), null, READ, HttpStatus.OK);
        controlElementsAccess(user1, List.of(rootUuid1, rootUuid2, rootUuid3), null, READ, HttpStatus.OK);
        controlElementsAccess(user2, List.of(rootUuid1, rootUuid2, rootUuid3), null, READ, HttpStatus.OK);
        controlElementsAccess(user3, List.of(rootUuid1, rootUuid2, rootUuid3), null, READ, HttpStatus.OK);

        // Check WRITE access OK for each user on their own root directory
        controlElementsAccess(user1, List.of(rootUuid1), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user2, List.of(rootUuid2), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user3, List.of(rootUuid3), null, WRITE, HttpStatus.OK);

        // Check WRITE access also OK for other users' root directories (all users have write by default)
        controlElementsAccess(user1, List.of(rootUuid2), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user2, List.of(rootUuid1), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user3, List.of(rootUuid2), null, WRITE, HttpStatus.OK);

        // Check WRITE and READ access OK for admin user
        controlElementsAccess(ADMIN_USER, List.of(rootUuid2, rootUuid1, rootUuid3), null, WRITE, HttpStatus.OK);
        controlElementsAccess(ADMIN_USER, List.of(rootUuid2, rootUuid1, rootUuid3), null, READ, HttpStatus.OK);

        // Check WRITE access OK on multiple elements for all users (all users have write by default)
        controlElementsAccess(user1, List.of(rootUuid1, rootUuid2, rootUuid3), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user2, List.of(rootUuid1, rootUuid2, rootUuid3), null, WRITE, HttpStatus.OK);
        controlElementsAccess(user3, List.of(rootUuid1, rootUuid2, rootUuid3), null, WRITE, HttpStatus.OK);
    }

    @Test
    void testElements() throws Exception {
        checkRootDirectories("user1", List.of());
        checkRootDirectories("user2", List.of());
        // Create directory tree for user1 : root1 -> dir1 -> element of type TYPE_01
        UUID rootUuid1 = insertRootDirectory("user1", "root1");
        UUID dirUuid1 = insertSubElement(rootUuid1, toElementAttributes(null, "dir1", DIRECTORY, "user1"));
        UUID eltUuid1 = insertSubElement(dirUuid1, toElementAttributes(null, "elementName1", TYPE_01, "user1"));

        UUID rootUuid3 = insertRootDirectory("user1", "root3");
        UUID dirUuid3 = insertSubElement(rootUuid3, toElementAttributes(null, "dir3", DIRECTORY, "user1"));
        UUID eltUuid3 = insertSubElement(dirUuid3, toElementAttributes(null, "elementName3", TYPE_01, "user1"));

        // Create directory tree for user2 : root2 -> dir2 -> element of type TYPE_01
        UUID rootUuid2 = insertRootDirectory("user2", "root2");
        UUID dirUuid2 = insertSubElement(rootUuid2, toElementAttributes(null, "dir2", DIRECTORY, "user2"));
        UUID eltUuid2 = insertSubElement(dirUuid2, toElementAttributes(null, "elementName2", TYPE_01, "user2"));

        UUID rootUuid4 = insertRootDirectory("user2", "root4");
        UUID dirUuid4 = insertSubElement(rootUuid4, toElementAttributes(null, "dir4", DIRECTORY, "user2"));
        UUID eltUuid4 = insertSubElement(dirUuid4, toElementAttributes(null, "elementName4", TYPE_01, "user2"));

        // - ROOT1 (USER1)
        //      - DIR1
        //          - ELEMENT1
        // - ROOT2 (USER2)
        //      - DIR2
        //          - ELEMENT2
        // - ROOT3 (USER1)
        //      - DIR3
        //          - ELEMENT3
        // - ROOT4 (USER2)
        //      - DIR4
        //          - ELEMENT4

        // All elements are readable by all users (all users have read by default)
        controlElementsAccess("user1", List.of(rootUuid1, rootUuid2, dirUuid1, dirUuid2, eltUuid1, eltUuid2), null, READ, HttpStatus.OK);
        controlElementsAccess("user2", List.of(rootUuid1, rootUuid2, dirUuid1, dirUuid2, eltUuid1, eltUuid2), null, READ, HttpStatus.OK);

        // Write access OK for each user on their own elements
        controlElementsAccess("user1", List.of(rootUuid1, dirUuid1, eltUuid1), null, WRITE, HttpStatus.OK);
        controlElementsAccess("user2", List.of(rootUuid2, dirUuid2, eltUuid2), null, WRITE, HttpStatus.OK);

        // Write access also OK for other users' elements (all users have write by default)
        controlElementsAccess("user1", List.of(rootUuid2, dirUuid2, eltUuid2), null, WRITE, HttpStatus.OK);
        controlElementsAccess("user2", List.of(rootUuid1, dirUuid1, eltUuid1), null, WRITE, HttpStatus.OK);
        controlElementsAccess("user1", List.of(eltUuid2), null, WRITE, HttpStatus.OK);
        controlElementsAccess("user2", List.of(eltUuid1), null, WRITE, HttpStatus.OK);

        // Write access OK for admin user
        controlElementsAccess(ADMIN_USER, List.of(rootUuid2, dirUuid2, eltUuid2), null, WRITE, HttpStatus.OK);
        controlElementsAccess(ADMIN_USER, List.of(eltUuid2), null, WRITE, HttpStatus.OK);

        // Write access OK for move within any folder (all users have write by default)
        // user1 moves element3 to directory1 (OK)
        controlElementsAccess("user1", List.of(eltUuid3), dirUuid1, WRITE, HttpStatus.OK);
        // user2 moves element4 to directory2 (OK)
        controlElementsAccess("user2", List.of(eltUuid4), dirUuid2, WRITE, HttpStatus.OK);

        // Write access also OK for cross-user moves (all users have write by default)
        // user1 moves element3 to directory2 (OK)
        controlElementsAccess("user1", List.of(eltUuid3), dirUuid2, WRITE, HttpStatus.OK);
        // user2 moves element4 to directory3 (OK)
        controlElementsAccess("user2", List.of(eltUuid4), dirUuid3, WRITE, HttpStatus.OK);
        // admin user moves element3 to directory2 (OK)
        controlElementsAccess(ADMIN_USER, List.of(eltUuid3), dirUuid2, WRITE, HttpStatus.OK);
    }

    @Test
    void testExistence() throws Exception {
        // Insert root directory with same name not allowed
        UUID rootUuid1 = insertRootDirectory("user1", "root1");
        insertRootDirectory("user1", "root1", HttpStatus.CONFLICT);

        // Insert elements with same name in a directory not allowed
        UUID dirUuid1 = insertSubElement(rootUuid1, toElementAttributes(null, "dir1", DIRECTORY, "user1"));
        insertSubElement(rootUuid1, toElementAttributes(null, "dir1", DIRECTORY, "user1"), HttpStatus.CONFLICT);
        insertSubElement(dirUuid1, toElementAttributes(null, "elementName1", TYPE_01, "user1"));
        insertSubElement(dirUuid1, toElementAttributes(null, "elementName1", TYPE_01, "user1"), HttpStatus.CONFLICT);
        insertSubElement(dirUuid1, toElementAttributes(null, "elementName1", TYPE_01, ADMIN_USER), HttpStatus.CONFLICT);
    }

    @Test
    void testDirectoryContentWithPermissions() throws Exception {
        // user1 owns a dir with 2 sub-dirs
        UUID rootUuid1 = insertRootDirectory("user1", "root1");
        UUID dirUuid1 = insertSubElement(rootUuid1, toElementAttributes(null, "dir1", DIRECTORY, "user1"));
        UUID dirUuid2 = insertSubElement(rootUuid1, toElementAttributes(null, "dir2", DIRECTORY, "user1"));

        // both user1 ans user2 can see them
        assertEquals(2, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user1").size());
        assertEquals(2, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user2").size());

        // user1 restraints access to dir2
        List<PermissionDTO> newPermissions = List.of(
                new PermissionDTO(false, List.of(), PermissionType.READ),
                new PermissionDTO(false, List.of(), PermissionType.WRITE)
        );
        updateDirectoryPermissions("user1", dirUuid2, newPermissions).andExpect(status().isOk());

        // only user1 still sees 2 sub-dirs ; users2 only 1
        assertEquals(2, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user1").size());
        assertEquals(1, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user2").size());

        // user1 restraints access to dir1
        updateDirectoryPermissions("user1", dirUuid1, newPermissions).andExpect(status().isOk());

        // only user1 still sees 2 sub-dirs ; users2 nothing
        assertEquals(2, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user1").size());
        assertEquals(0, directoryService.getDirectoryElements(rootUuid1, List.of(DIRECTORY), false, "user2").size());
    }

    @Test
    void testSetDirectoryPermissions() throws Exception {
        UUID rootDirectoryUuid = insertRootDirectory(ADMIN_USER, "root1");

        // Test case 1: Admin can set permissions
        List<PermissionDTO> newPermissions = List.of(
                new PermissionDTO(false, List.of(GROUP_ONE_ID), PermissionType.READ),
                new PermissionDTO(false, List.of(GROUP_ONE_ID, GROUP_TWO_ID), PermissionType.WRITE),
                new PermissionDTO(false, List.of(GROUP_TWO_ID), PermissionType.MANAGE)
        );

        // Update permissions as admin
        updateDirectoryPermissions(ADMIN_USER, rootDirectoryUuid, newPermissions)
                .andExpect(status().isOk());

        // Verify permissions were updated
        List<PermissionDTO> updatedPermissions = parsePermissions(getDirectoryPermissions(ADMIN_USER, rootDirectoryUuid)
                .andExpect(status().isOk())
                .andReturn());

        List<PermissionDTO> expectedPermissions = List.of(
                new PermissionDTO(false, List.of(), PermissionType.READ),
                new PermissionDTO(false, List.of(GROUP_ONE_ID), PermissionType.WRITE),
                new PermissionDTO(false, List.of(GROUP_TWO_ID), PermissionType.MANAGE)
        );

        assertTrue(new MatcherJson<>(objectMapper, expectedPermissions).matchesSafely(updatedPermissions));

        // Test case 2: Regular user without manage permission can't update
        List<PermissionDTO> userOnePermissions = List.of(
                new PermissionDTO(true, List.of(), PermissionType.READ)
        );

        updateDirectoryPermissions(USER_ONE, rootDirectoryUuid, userOnePermissions)
                .andExpect(status().isForbidden());

        // Test case 3: User with manage permission can update
        // Grant manage permission to USER_TWO's group
        grantGroupPermission(rootDirectoryUuid, GROUP_TWO_ID, PermissionType.MANAGE);

        // Now USER_TWO should be able to update permissions
        List<PermissionDTO> userTwoPermissions = List.of(
                new PermissionDTO(true, List.of(GROUP_ONE_ID), PermissionType.READ),
                new PermissionDTO(true, List.of(GROUP_TWO_ID, GROUP_ONE_ID), PermissionType.WRITE)
        );

        updateDirectoryPermissions(USER_TWO, rootDirectoryUuid, userTwoPermissions)
                .andExpect(status().isOk());

        // Verify permissions were updated
        List<PermissionDTO> finalPermissions = parsePermissions(getDirectoryPermissions(ADMIN_USER, rootDirectoryUuid)
                .andExpect(status().isOk())
                .andReturn());
        // expected permissions should be just the WRITE permission for all users since WRITE = READ + WRITE
        expectedPermissions = List.of(
                new PermissionDTO(true, List.of(), PermissionType.READ),
                new PermissionDTO(true, List.of(), PermissionType.WRITE),
                new PermissionDTO(false, List.of(), PermissionType.MANAGE)
        );
        assertTrue(new MatcherJson<>(objectMapper, expectedPermissions).matchesSafely(finalPermissions));

        // Test case 4: Non-existent directory returns 404
        UUID nonExistentUuid = UUID.randomUUID();

        updateDirectoryPermissions(ADMIN_USER, nonExistentUuid, newPermissions)
                .andExpect(status().isNotFound());

        // Test case 5: Not Directory
        UUID elementUuid = insertSubElement(rootDirectoryUuid, toElementAttributes(null, "elementName1", TYPE_01, ADMIN_USER));

        updateDirectoryPermissions(ADMIN_USER, elementUuid, newPermissions)
                .andExpect(status().isForbidden());
    }

    @Test
    void testGetDirectoryPermissions() throws Exception {
        UUID rootDirectoryUuid = insertRootDirectory(ADMIN_USER, "root1");

        // Test case 1: Admin user can retrieve permissions
        MvcResult result = getDirectoryPermissions(ADMIN_USER, rootDirectoryUuid)
                .andExpect(status().isOk())
                .andReturn();
        List<PermissionDTO> adminPermissions = parsePermissions(result);
        // By default: all users have read and write; only creator has manage
        List<PermissionDTO> expectedPermissions = List.of(
                new PermissionDTO(true, List.of(), PermissionType.READ),
                new PermissionDTO(true, List.of(), PermissionType.WRITE),
                new PermissionDTO(false, List.of(), PermissionType.MANAGE)
        );
        assertTrue(new MatcherJson<>(objectMapper, expectedPermissions).matchesSafely(adminPermissions));

        // Test case 2: Regular user without access gets 403
        //first delete all permissions
        permissionRepository.deleteAll();
        getDirectoryPermissions(USER_ONE, rootDirectoryUuid)
                .andExpect(status().isForbidden());

        // Test case 3: User with group permission can access
        // Grant group permission
        grantGroupPermission(rootDirectoryUuid, GROUP_ONE_ID, PermissionType.READ);

        // User should now have access
        result = getDirectoryPermissions(USER_ONE, rootDirectoryUuid)
                .andExpect(status().isOk())
                .andReturn();
        List<PermissionDTO> userPermissions = parsePermissions(result);
        expectedPermissions = List.of(
                new PermissionDTO(false, List.of(GROUP_ONE_ID), PermissionType.READ),
                new PermissionDTO(false, List.of(), PermissionType.WRITE),
                new PermissionDTO(false, List.of(), PermissionType.MANAGE)
        );

        // Should see the same permissions as admin
        assertTrue(new MatcherJson<>(objectMapper, expectedPermissions).matchesSafely(userPermissions));
    }

    private ResultActions getDirectoryPermissions(String userId, UUID directoryUuid) throws Exception {
        MockHttpServletRequestBuilder request = get(PERMISSIONS_API_PATH, directoryUuid)
                .header(USER_ID_HEADER, userId)
                .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE);

        return mockMvc.perform(request);
    }

    private ResultActions updateDirectoryPermissions(String userId, UUID directoryUuid,
                                                     List<PermissionDTO> permissions) throws Exception {
        MockHttpServletRequestBuilder request = put(PERMISSIONS_API_PATH, directoryUuid)
                .header(USER_ID_HEADER, userId)
                .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(permissions));

        return mockMvc.perform(request);
    }

    private List<PermissionDTO> parsePermissions(MvcResult result) throws Exception {
        return objectMapper.readValue(
                result.getResponse().getContentAsString(),
                new TypeReference<List<PermissionDTO>>() { }
        );
    }

    private void grantGroupPermission(UUID directoryUuid, UUID groupId, PermissionType permissionType) {
        PermissionEntity permission = switch (permissionType) {
            case READ -> PermissionEntity.read(directoryUuid, "", groupId.toString());
            case WRITE -> PermissionEntity.write(directoryUuid, "", groupId.toString());
            case MANAGE -> PermissionEntity.manage(directoryUuid, "", groupId.toString());
        };

        permissionRepository.save(permission);
    }

    @Test
    void testGetElementsPermissions() throws Exception {
        UUID openDir = insertRootDirectory(ADMIN_USER, "openDir");
        UUID restrictedDir = insertRootDirectory(ADMIN_USER, "restrictedDir");

        UUID openElement = insertSubElement(openDir, toElementAttributes(null, "openElement", TYPE_01, ADMIN_USER));
        UUID restrictedElement = insertSubElement(restrictedDir, toElementAttributes(null, "restrictedElement", TYPE_01, ADMIN_USER));
        UUID unknownElement = UUID.randomUUID();

        // Only GROUP_TWO may write into restrictedDir, while USER_ONE belongs to GROUP_ONE
        updateDirectoryPermissions(ADMIN_USER, restrictedDir, List.of(
                new PermissionDTO(true, List.of(), READ),
                new PermissionDTO(false, List.of(GROUP_TWO_ID), WRITE)
        )).andExpect(status().isOk());

        // openDir is left writable to all users, while USER_ONE can only read restrictedDir
        assertThat(getElementsPermissions(USER_ONE, List.of(openElement, restrictedElement)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(openElement, WRITE, restrictedElement, READ));

        // USER_TWO belongs to GROUP_TWO, so it may write into restrictedDir too
        assertThat(getElementsPermissions(USER_TWO, List.of(openElement, restrictedElement)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(openElement, WRITE, restrictedElement, WRITE));

        // An unknown element is left out, and so is an element no permission is held on at all
        assertThat(getElementsPermissions(USER_ONE, List.of(unknownElement))).isEmpty();

        // A user belonging to no group holds what all users are given, and nothing more
        assertThat(getElementsPermissions("USER_WITHOUT_GROUP", List.of(openElement, restrictedElement)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(openElement, WRITE, restrictedElement, READ));

        // An explore admin manages everything that exists
        assertThat(getElementsPermissions(ADMIN_USER, List.of(openElement, restrictedElement, unknownElement)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(openElement, MANAGE, restrictedElement, MANAGE));
    }

    @Test
    void testGetElementsPermissionsReadsTheWholeBatchAtOnce() throws Exception {
        UUID firstDir = insertRootDirectory(ADMIN_USER, "firstDir");
        UUID secondDir = insertRootDirectory(ADMIN_USER, "secondDir");
        List<UUID> elements = List.of(
                insertSubElement(firstDir, toElementAttributes(null, "first", TYPE_01, ADMIN_USER)),
                insertSubElement(firstDir, toElementAttributes(null, "second", TYPE_01, ADMIN_USER)),
                insertSubElement(secondDir, toElementAttributes(null, "third", TYPE_01, ADMIN_USER)));

        SQLStatementCountValidator.reset();

        assertThat(getElementsPermissions(USER_ONE, elements)).hasSize(3);

        // one read of the elements and one of the permissions that apply to the user, whatever the size of the batch
        assertRequestsCount(2, 0, 0, 0);
    }

    /**
     * Helper method asking what the user may do with each of the given elements
     */
    private Map<UUID, PermissionType> getElementsPermissions(String userId, List<UUID> elementUuids) throws Exception {
        String ids = elementUuids.stream().map(UUID::toString).collect(Collectors.joining(","));

        MvcResult result = mockMvc.perform(get("/v1/elements/permissions")
                        .param("ids", ids)
                        .header(USER_ID_HEADER, userId)
                        .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE))
                .andExpect(status().isOk())
                .andReturn();

        return objectMapper.readValue(result.getResponse().getContentAsString(), new TypeReference<>() { });
    }

    @Test
    void testRecursiveChecks() throws Exception {
        // Setup test users and directories
        String user1 = "user1";
        String user2 = "user2";

        // Create root directories for different users
        UUID rootDir1User1 = insertRootDirectory(user1, "rootDir1User1");
        UUID rootDir2User1 = insertRootDirectory(user1, "rootDir2User1");
        UUID rootDir1User2 = insertRootDirectory(user2, "rootDir1User2");
        UUID rootDirAdmin = insertRootDirectory(ADMIN_USER, "rootDirAdmin");

        // Create a complex directory structure for testing
        // rootDir1User1 (owned by user1)
        // └── dir1User1 (owned by user1)
        //     └── subDir1 (owned by ADMIN_USER)
        UUID dir1User1 = insertSubElement(rootDir1User1, toElementAttributes(null, "dir1User1", DIRECTORY, user1));
        UUID dir2User1 = insertSubElement(rootDir2User1, toElementAttributes(null, "dir2User1", DIRECTORY, user1));
        insertSubElement(dir1User1, toElementAttributes(null, "subDir1", DIRECTORY, ADMIN_USER));

        // Create test element in user2's directory
        UUID elementUser2 = insertSubElement(rootDir1User2, toElementAttributes(null, "element1", TYPE_01, user2));

        // =========== TEST SCENARIOS ============

        // 1. User2 tries to modify user1's directory (OK: all users have write by default)
        MvcResult result = performPermissionCheck(user2, List.of(dir1User1), null, WRITE, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 2. User1 tries to move their directory to user2's root directory (OK: all users have write by default)
        result = performPermissionCheck(user1, List.of(dir1User1), rootDir1User2, WRITE, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 3. CHILD_PERMISSION OK : User1 tries to move a directory containing admin-owned subdirectory
        result = performPermissionCheck(user1, List.of(dir1User1), dir2User1, WRITE, true);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 4. ALLOWED: Admin can move any directory (even with recursive check)
        result = performPermissionCheck(ADMIN_USER, List.of(dir1User1), rootDirAdmin, WRITE, true);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 5. ALLOWED: User1 can move their own directory when recursive check is disabled
        result = performPermissionCheck(user1, List.of(dir1User1), dir2User1, WRITE, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 6. READ Permission: Users can read directories (ALL_USERS has READ)
        result = performPermissionCheck(user2, List.of(rootDir1User1), null, READ, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 7. MANAGE Permission: User cannot manage another user's directory
        result = performPermissionCheck(user2, List.of(rootDir1User1), null, PermissionType.MANAGE, false);
        assertPermissionResult(result, HttpStatus.FORBIDDEN, DirectoryBusinessErrorCode.DIRECTORY_PARENT_PERMISSION_DENIED);

        // 8. Multiple directories: write OK for all (all users have write by default)
        result = performPermissionCheck(user1, List.of(rootDir1User1, rootDir1User2), null, WRITE, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // 9. Test moving multiple elements with different parents: write OK for all (all users have write by default)
        result = performPermissionCheck(user1, List.of(dir1User1, elementUser2), rootDirAdmin, WRITE, false);
        assertPermissionResult(result, HttpStatus.OK, null);

        // Missing elements return 404 even when the request also contains an existing element.
        result = performPermissionCheck(user1, List.of(dir1User1, UUID.randomUUID()), null, WRITE, false);
        assertPermissionResult(result, HttpStatus.NOT_FOUND, DirectoryBusinessErrorCode.DIRECTORY_SOME_ELEMENTS_ARE_MISSING);

        // Explore admins must also receive 404 for missing elements.
        result = performPermissionCheck(ADMIN_USER, List.of(dir1User1, UUID.randomUUID()), null, WRITE, false);
        assertPermissionResult(result, HttpStatus.NOT_FOUND, DirectoryBusinessErrorCode.DIRECTORY_SOME_ELEMENTS_ARE_MISSING);
    }

    /**
     * Helper method to perform a permission check and return the MvcResult
     */
    private MvcResult performPermissionCheck(String userId, List<UUID> elementUuids,
                                             UUID targetDirectoryUuid, PermissionType permissionType,
                                             boolean recursiveCheck) throws Exception {
        String ids = elementUuids.stream().map(UUID::toString).collect(Collectors.joining(","));

        return mockMvc.perform(get("/v1/elements/authorized")
                        .param("ids", ids)
                        .param("accessType", permissionType.name())
                        .param("recursiveCheck", String.valueOf(recursiveCheck))
                        .param("targetDirectoryUuid", targetDirectoryUuid != null ? targetDirectoryUuid.toString() : "")
                        .header("userId", userId)
                        .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE))
                .andReturn();
    }

    /**
     * Helper method to assert the permission check result
     */
    private void assertPermissionResult(MvcResult result, HttpStatus expectedStatus, DirectoryBusinessErrorCode expectedBusinessCode) throws UnsupportedEncodingException, JsonProcessingException {
        assertEquals(expectedStatus.value(), result.getResponse().getStatus(), "Status code should match");

        if (expectedBusinessCode != null) {
            assertEquals(expectedBusinessCode.value(),
                    objectMapper.readValue(result.getResponse().getContentAsString(), PowsyblWsProblemDetail.class).getBusinessErrorCode(),
                    "Business code in problem detail should match");
        }
    }

    private UUID insertSubElement(UUID parentDirectoryUUid, ElementAttributes subElementAttributes) throws Exception {
        String response = insertSubElement(parentDirectoryUUid, subElementAttributes, HttpStatus.OK)
                .getResponse()
                .getContentAsString();
        return objectMapper.readValue(response, ElementAttributes.class).getElementUuid();
    }

    private MvcResult insertSubElement(UUID parentDirectoryUUid, ElementAttributes subElementAttributes, HttpStatus expectedStatus) throws Exception {
        return mockMvc.perform(post("/v1/directories/" + parentDirectoryUUid + "/elements")
                .header("userId", subElementAttributes.getOwner())
                .header(USER_ROLES_HEADER, subElementAttributes.getOwner().equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(subElementAttributes)))
                .andExpect(status().is(new IsEqual<>(expectedStatus.value())))
                .andReturn();
    }

    private void controlElementsAccess(String userId, List<UUID> uuids, UUID targetDirectoryUuid, PermissionType accessType, HttpStatus expectedStatus) throws Exception {
        MvcResult result = performPermissionCheck(userId, uuids, targetDirectoryUuid, accessType, false);
        assertPermissionResult(result, expectedStatus, null);
    }

    private void checkRootDirectories(String userId, List<ElementAttributes> list) throws Exception {
        String response = mockMvc.perform(get("/v1/root-directories")
                                            .header("userId", userId)
                                            .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE)
                                            .accept(MediaType.APPLICATION_JSON))
                                 .andExpectAll(status().isOk(), content().contentType(APPLICATION_JSON_VALUE))
                                 .andReturn()
                                 .getResponse()
                                 .getContentAsString();

        List<ElementAttributes> elementAttributes = objectMapper.readerForListOf(ElementAttributes.class).readValue(response);
        assertTrue(new MatcherJson<>(objectMapper, list).matchesSafely(elementAttributes));
    }

    private UUID insertRootDirectory(String userId, String rootDirectoryName) throws Exception {
        MockHttpServletResponse response = insertRootDirectory(userId, rootDirectoryName, HttpStatus.OK).getResponse();
        assertNotNull(response);
        assertEquals(APPLICATION_JSON_VALUE, response.getContentType());
        return objectMapper.readValue(response.getContentAsString(), ElementAttributes.class).getElementUuid();
    }

    private MvcResult insertRootDirectory(String userId, String rootDirectoryName, HttpStatus expectedStatus) throws Exception {
        return mockMvc.perform(post("/v1/root-directories")
                .header("userId", userId)
                .header(USER_ROLES_HEADER, userId.equals(ADMIN_USER) ? ADMIN_ROLE : USER_ROLE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new RootDirectoryAttributes(rootDirectoryName, userId, null, null, null, null))))
                .andExpect(status().is(new IsEqual<>(expectedStatus.value())))
                .andReturn();
    }
}
