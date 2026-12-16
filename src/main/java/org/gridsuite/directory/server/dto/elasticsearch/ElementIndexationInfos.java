/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.dto.elasticsearch;

import lombok.Builder;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Directory data of an element published to the indexation consumer (in explore-server).
 * <p>
 * Those are only the data known by the directory-server: some of them may be overridden by the consumer
 * depending on the element type (for example the name of a MODIFICATION is stored in the network-modification-server
 * and is null here).
 *
 * @param parentId the parent directory uuid, or the element uuid itself for a root directory
 * @param pathUuid uuids of the ancestors of the element, from the root directory to the parent directory
 * @param pathName names of the ancestors of the element, from the root directory to the parent directory
 *
 * @author Mathieu Deharbe <mathieu.deharbe at rte-france.com>
 */
@Builder
public record ElementIndexationInfos(
        UUID id,
        String name,
        UUID parentId,
        String type,
        String owner,
        Instant lastModificationDate,
        List<UUID> pathUuid,
        List<String> pathName
) { }
