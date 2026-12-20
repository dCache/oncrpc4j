/*
 * Copyright (c) 2026 Deutsches Elektronen-Synchroton,
 * Member of the Helmholtz Association, (DESY), HAMBURG, GERMANY
 *
 * This library is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Library General Public License as
 * published by the Free Software Foundation; either version 2 of the
 * License, or (at your option) any later version.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Library General Public License for more details.
 *
 * You should have received a copy of the GNU Library General Public
 * License along with this program (see the file COPYING.LIB for more
 * details); if not, write to the Free Software Foundation, Inc.,
 * 675 Mass Ave, Cambridge, MA 02139, USA.
 */
package org.dcache.oncrpc4j.rpc;

import java.time.Duration;

/**
 * Immutable configuration for transport-level write backpressure.
 *
 * @param maxAsyncWriteQueueSize maximum async write queue size in bytes.
 *                               Zero disables the backpressure check.
 * @param onQueueFull            behavior when the queue is full.
 * @param sendStallTimeout       duration after which a connection with no write
 *                               progress is closed. Zero disables stall detection.
 */
public record BackPressureConfig(
        int maxAsyncWriteQueueSize,
        OnQueueFull onQueueFull,
        Duration sendStallTimeout) {

    /**
     * Default configuration: all backpressure features disabled.
     */
    public static final BackPressureConfig DISABLED = new BackPressureConfig(
            0, OnQueueFull.FAIL, Duration.ZERO);

    public BackPressureConfig {
        if (maxAsyncWriteQueueSize < 0) {
            throw new IllegalArgumentException("maxAsyncWriteQueueSize must be non-negative");
        }
        if (onQueueFull == null) {
            throw new IllegalArgumentException("onQueueFull must not be null");
        }
        if (sendStallTimeout == null) {
            throw new IllegalArgumentException("sendStallTimeout must not be null");
        }
        if (sendStallTimeout.isNegative()) {
            throw new IllegalArgumentException("sendStallTimeout must not be negative");
        }
    }

    /**
     * Returns true if backpressure (queue size limit) is enabled.
     */
    public boolean isBackpressureEnabled() {
        return maxAsyncWriteQueueSize > 0;
    }

    /**
     * Returns true if stall detection is enabled.
     */
    public boolean isStallDetectionEnabled() {
        return !sendStallTimeout.isZero();
    }
}
