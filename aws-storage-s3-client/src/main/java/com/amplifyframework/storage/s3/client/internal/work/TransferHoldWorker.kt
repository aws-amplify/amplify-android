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

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * A scope's hold work (§5.9, D44): WorkManager builds it by this frozen class name with the reflective
 * `(Context, WorkerParameters)` constructor, and while it runs it keeps the process running for the scope's
 * coordinator, which lets it go once nothing is runnable. Never rename or move it: saved work names it (G7).
 */
internal class TransferHoldWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (
        runHold(
            id,
            runAttemptCount,
            inputData,
            tags,
            { TransferRuntime.get(applicationContext) },
            { isStopped },
            ::stopReasonOrNull
        )
    ) {
        HoldResult.SUCCESS -> Result.success()
        HoldResult.RETRY -> Result.retry()
        HoldResult.FAILURE -> Result.failure()
    }

    // getStopReason is API 31+; isStopped works on every level (WM:ListenableWorker.java:272-288).
    private fun stopReasonOrNull(): Int? = if (Build.VERSION.SDK_INT >= 31) stopReason else null
}

/** What one hold run came to, as WorkManager's results. */
internal enum class HoldResult { SUCCESS, RETRY, FAILURE }

/**
 * One run of hold work [id], the worker's [attempt]: decodes its scope from [data] and [tags], attaches to the scope's
 * coordinator in [runtime], headless if no client is registered, and waits for the coordinator to let it go; it
 * detaches whatever happens, without suspending, saying whether it retried. Work of a foreign or newer format fails.
 * Only a stop's cancellation propagates, as WorkManager expects; any other exception while it waits is a bug, retried,
 * so it never FAILs the work.
 */
internal suspend fun runHold(
    id: UUID,
    attempt: Int,
    data: Data,
    tags: Set<String>,
    runtime: () -> TransferRuntime,
    isStopped: () -> Boolean,
    stopReason: () -> Int?
): HoldResult {
    val engine = runtime()
    val scope = when (val decoded = HoldWorkData.decode(data, tags)) {
        is HoldWorkData.Decoded.Scope -> decoded.scope
        is HoldWorkData.Decoded.Refused -> {
            engine.environment.logger.warn { "Transfer hold work $id ends failed: ${decoded.reason}." }
            return HoldResult.FAILURE
        }
    }
    val coordinator = try {
        engine.registry.coordinator(scope)
    } catch (e: IllegalStateException) {
        // Its runtime has stopped, which only tests do.
        return HoldResult.RETRY
    }
    val run = HoldRun(id, scope, attempt)
    if (!coordinator.attachHold(run)) return HoldResult.RETRY
    var result = HoldResult.RETRY
    try {
        result = when (run.outcome.await()) {
            HoldOutcome.IDLE -> HoldResult.SUCCESS
            HoldOutcome.RETRY -> HoldResult.RETRY
        }
    } catch (e: CancellationException) {
        if (isStopped()) throw e
        result = HoldResult.RETRY
    } catch (e: Exception) {
        result = HoldResult.RETRY
    } finally {
        val stopped = isStopped()
        val retried = !stopped && result == HoldResult.RETRY
        coordinator.detachHold(run, stopped = stopped, retried = retried, stopReason = stopReason())
    }
    return result
}
