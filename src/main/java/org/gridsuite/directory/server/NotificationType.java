/**
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.gridsuite.directory.server;

/**
 * @author Joris Mancini <joris.mancini_externe at rte-france.com>
 */
enum NotificationType {
    DELETE_DIRECTORY,
    ADD_DIRECTORY,
    UPDATE_DIRECTORY,
    /** A root directory itself changed (renamed, metadata, moved out of the roots): the roots list changed */
    UPDATE_ROOT_DIRECTORY,
    UPDATE_SHARED_ELEMENT
}
