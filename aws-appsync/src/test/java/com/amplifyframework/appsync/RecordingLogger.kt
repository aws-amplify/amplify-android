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
package com.amplifyframework.appsync

import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.logging.Logger

/** A [Logger] that keeps what it is given, so a test can assert on what was logged. */
internal class RecordingLogger : Logger {
    data class Entry(val level: LogLevel, val message: String, val cause: Throwable?)

    val entries = mutableListOf<Entry>()

    override fun log(level: LogLevel, cause: Throwable?, message: () -> String) {
        entries += Entry(level, message(), cause)
    }

    override fun log(level: LogLevel, message: String, cause: Throwable?) {
        entries += Entry(level, message, cause)
    }
}
