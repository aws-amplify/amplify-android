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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.logging.Logger

/**
 * Logs through [delegate], dropping what its sinks, which are app code called synchronously, throw: the log is lost,
 * and the work that logged goes on as if the sink had taken it.
 */
internal class GuardedLogger private constructor(private val delegate: Logger) : Logger {
    override fun log(level: LogLevel, cause: Throwable?, message: () -> String) {
        try {
            delegate.log(level, cause, message)
        } catch (e: Throwable) {
            // Nowhere to report it but the sink that threw.
        }
    }

    override fun log(level: LogLevel, message: String, cause: Throwable?) {
        try {
            delegate.log(level, message, cause)
        } catch (e: Throwable) {
            // Nowhere to report it but the sink that threw.
        }
    }

    companion object {
        /** [logger] behind a guard, once: a guarded logger is returned as it is. */
        fun of(logger: Logger): Logger = logger as? GuardedLogger ?: GuardedLogger(logger)
    }
}
