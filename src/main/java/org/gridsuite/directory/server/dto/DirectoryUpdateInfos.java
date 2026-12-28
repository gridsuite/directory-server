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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What one operation updated, sent as the payload of a single directory update notification.
 *
 * @author Hugo Marcellin <hugo.marcelin at rte-france.com>
 */
@Getter
@EqualsAndHashCode
public class DirectoryUpdateInfos {
    /** directories whose content changed: their listing must be refetched */
    private final Set<UUID> directoryUuids = new LinkedHashSet<>();
    /** root directories which themselves changed (created, deleted, updated, moved, subdirectories): the roots list must be refetched */
    private final Set<UUID> changedRoots = new LinkedHashSet<>();
    /** the elements created, updated, moved or deleted */
    private final Set<UUID> elementUuids = new LinkedHashSet<>();
    private final List<String> elementNames = new ArrayList<>();

    /**
     * An element was added to, removed from or updated in this directory.
     */
    public DirectoryUpdateInfos addDirectory(UUID directoryUuid) {
        directoryUuids.add(Objects.requireNonNull(directoryUuid));
        return this;
    }

    /**
     * The element was created, updated, moved or deleted.
     */
    public DirectoryUpdateInfos addElement(DirectoryElementEntity element) {
        elementUuids.add(element.getId());
        elementNames.add(element.getName());
        return addParentDirectory(element);
    }

    /**
     * The parent directory lists the element: its content changed. A root directory has no parent: the roots list changed.
     */
    public DirectoryUpdateInfos addParentDirectory(DirectoryElementEntity element) {
        if (element.getParentId() == null) {
            changedRoots.add(element.getId());
        } else {
            directoryUuids.add(element.getParentId());
        }
        return this;
    }

    public static DirectoryUpdateInfos ofDirectory(UUID directoryUuid) {
        return new DirectoryUpdateInfos().addDirectory(directoryUuid);
    }

    public static DirectoryUpdateInfos ofElement(DirectoryElementEntity element) {
        return new DirectoryUpdateInfos().addElement(element);
    }
}
