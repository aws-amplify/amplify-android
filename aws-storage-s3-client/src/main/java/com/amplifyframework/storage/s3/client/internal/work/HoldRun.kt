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
package com.amplifyframework.storage.s3.client.internal.work

import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred

/**
 * One run of [scope]'s hold work, WorkManager's work [id], attached to the scope's coordinator until it detaches; runs
 * are compared by identity. [attempt] is the worker's `runAttemptCount`, the runs before this one, stops included,
 * which WorkManager's `WorkInfo` shows one higher while this run runs. [startedWithNetwork] says whether WorkManager
 * gave it a network, as only a JobScheduler start does (API 28+): such a run is job-backed (§5.8). The coordinator
 * completes [outcome] once, off its pump.
 */
internal class HoldRun(val id: UUID, val scope: ScopeKey, val attempt: Int, val startedWithNetwork: Boolean = false) {
    /**
     * No parent job, and the engine never cancels it, so a `CancellationException` from it is a bug or a collected
     * worker future (§5.9). The coordinator holds the run while it is attached, so the second can't happen.
     */
    val outcome = CompletableDeferred<HoldOutcome>()

    override fun toString(): String = "HoldRun($id, $attempt)"
}

/**
 * How the coordinator lets a run go (D44): [IDLE] once nothing is runnable for 5 s; [RETRY] while saved transfers wait
 * for a client's context, at once when the store's file can't be read, and when it shuts down.
 */
internal enum class HoldOutcome { IDLE, RETRY }
