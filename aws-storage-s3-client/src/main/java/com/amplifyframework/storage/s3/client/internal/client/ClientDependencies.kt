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
package com.amplifyframework.storage.s3.client.internal.client

import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import com.amplifyframework.foundation.logging.AmplifyLogging
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** What a client takes from its environment; tests pass their own through the client's internal constructor. */
internal class ClientDependencies(
    /**
     * The HTTP engine the SDK clients use unless `configureClient` replaces it, as even its block form `httpClient { }`
     * does with the SDK's default engine; set before `configureClient` runs; null for the SDK's; never closed.
     */
    val httpEngine: HttpClientEngine? = null,
    /**
     * The transfer engine the client registers in and transfers through, whose environment holds the engine's
     * dispatchers, clocks and store directory; null for the process's, [TransferRuntime.get].
     */
    val runtime: TransferRuntime? = null,
    /** The client's clocks; getUrl reads its signing time from [EngineClock.wallNow]. */
    val clock: EngineClock = EngineClock.Default,
    /** Where the client logs; made at construction, so it sees the sinks the app added before. */
    val logger: Logger = AmplifyLogging.logger<AmplifyS3Client>()
)

/**
 * The client's two clocks (D52), the plan's `TransferClock`: [now] for in-process deadlines, [wallNow] for stored
 * dates and getUrl's signing time.
 */
internal interface EngineClock {
    /** Monotonic nanoseconds, the clock `delay` uses; never compared across processes or after a restart. */
    fun now(): Long

    /** Milliseconds since the epoch, for record dates, the 7-day rules and getUrl's signing time. */
    fun wallNow(): Long

    /**
     * Returns at [deadline], in [now]'s nanoseconds, or later, and at once if it has passed; a cancel ends it with a
     * `CancellationException`, as `delay` does. It delays on the caller's dispatcher, whose clock [now] must be: the
     * system's, or a test's virtual time.
     */
    suspend fun sleepUntil(deadline: Long) {
        val wait = deadline - now()
        if (wait > 0) delay(wait.nanoseconds) else currentCoroutineContext().ensureActive()
    }

    /** The system's clocks. */
    object Default : EngineClock {
        override fun now(): Long = System.nanoTime()

        override fun wallNow(): Long = System.currentTimeMillis()
    }
}
