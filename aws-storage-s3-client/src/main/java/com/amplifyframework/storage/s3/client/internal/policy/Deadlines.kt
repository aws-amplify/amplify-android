/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at
 *
 *  http://aws.amazon.com/apache2.0
 *
 * or in the "license" file accompanying this file. This file is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package com.amplifyframework.storage.s3.client.internal.policy

import kotlin.time.Duration

/** A deadline, in the clock's monotonic nanoseconds, that never comes: no wake is armed for it. */
internal const val NEVER = Long.MAX_VALUE

/** `this + nanos` for [nanos] of 0 or more, or [NEVER] when that overflows: a deadline that far off never comes. */
internal fun Long.plusSaturating(nanos: Long): Long = if (this > NEVER - nanos) NEVER else this + nanos

/** This duration in whole nanoseconds, for a deadline: 0 when it isn't positive, [NEVER] when infinite or too long. */
internal val Duration.deadlineNanos: Long
    get() = when {
        !isPositive() -> 0
        isInfinite() -> NEVER
        else -> inWholeNanoseconds
    }
