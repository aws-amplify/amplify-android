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
package com.amplifyframework.storage.s3.client

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bounded polling, where a device test would otherwise sleep: a probe runs until it answers or a bound passes. The
 * bound is in real time, also inside `runTest`, whose own delays are virtual and would end a poll at once.
 */
internal object Await {
    /** A poll's bound unless its caller sets one. */
    val DEFAULT_TIMEOUT: Duration = 30.seconds

    /** The pause between two probes. */
    val DEFAULT_INTERVAL: Duration = 500.milliseconds

    /**
     * The first non-null answer of [probe], or null once [timeout] passes, cancelling a probe still running; a probe
     * that throws ends the poll with its error, and one that ignores cancellation, as Amplify Auth's waits do, outlasts
     * the bound. A test that gets null from an inconclusive run can skip with `assumeTrue`.
     */
    suspend fun <T : Any> firstOrNull(
        timeout: Duration = DEFAULT_TIMEOUT,
        interval: Duration = DEFAULT_INTERVAL,
        probe: suspend () -> T?
    ): T? = withContext(Dispatchers.Default) {
        withTimeoutOrNull(timeout) {
            var answer = probe()
            while (answer == null) {
                delay(interval)
                answer = probe()
            }
            answer
        }
    }

    /** Polls until [condition] holds; fails the test, naming [what] it waited for, if it doesn't within [timeout]. */
    suspend fun until(
        what: String,
        timeout: Duration = DEFAULT_TIMEOUT,
        interval: Duration = DEFAULT_INTERVAL,
        condition: suspend () -> Boolean
    ) {
        firstOrNull(timeout, interval) { true.takeIf { condition() } }
            ?: throw AssertionError("Gave up after $timeout waiting for $what.")
    }
}
