/*
  Copyright (c) 2026, RTE (http://www.rte-france.com)
  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server.dto;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.gridsuite.directory.server.repository.DirectoryElementEntity;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * @author Hugo Marcellin <hugo.marcelin at rte-france.com>
 * What one operation updated, sent as a single directory update notification: the directories whose content changed,
 * and the root directories which themselves changed (created, deleted, updated, moved, subdirectories), meaning the
 * roots list changed.
 */
@Getter
@EqualsAndHashCode
public class DirectoryUpdateInfos {
    private final Set<UUID> directoryUuids = new LinkedHashSet<>();
    private final Set<UUID> changedRoots = new LinkedHashSet<>();

    /**
     * An element was added to, removed from or updated in this directory.
     */
    public DirectoryUpdateInfos contentUpdated(UUID directoryUuid) {
        directoryUuids.add(Objects.requireNonNull(directoryUuid));
        return this;
    }

    public DirectoryUpdateInfos rootUpdated(UUID rootDirectoryUuid) {
        changedRoots.add(Objects.requireNonNull(rootDirectoryUuid));
        return this;
    }

    /**
     * The element itself was updated: it is listed in its parent's content, or in the roots list.
     */
    public DirectoryUpdateInfos elementUpdated(UUID elementUuid, UUID parentUuid) {
        return parentUuid == null ? rootUpdated(elementUuid) : contentUpdated(parentUuid);
    }

    public DirectoryUpdateInfos elementUpdated(DirectoryElementEntity element) {
        return elementUpdated(element.getId(), element.getParentId());
    }

    public boolean isEmpty() {
        return directoryUuids.isEmpty() && changedRoots.isEmpty();
    }
}
