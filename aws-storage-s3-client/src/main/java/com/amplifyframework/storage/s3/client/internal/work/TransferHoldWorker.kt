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
            Build.VERSION.SDK_INT >= 28 && network != null,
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
 * One run of hold work [id], the worker's [attempt], [withNetwork] if WorkManager gave it one: decodes its scope from
 * [data] and [tags], attaches to the scope's coordinator in [runtime], headless if no client is registered, and waits
 * for the coordinator to let it go; it detaches whatever happens, without suspending, saying how it ended. Work of a
 * foreign or newer format fails. Only a stop's cancellation propagates, as WorkManager expects; any other exception
 * while it waits is a bug, retried, so the worker never returns failure for an attached run.
 *
 * WorkManager still FAILs the work, past this `catch`, if the worker's future is collected while it waits: its
 * completer is reachable only through what the run awaits (spike S14). That can't happen here: [TransferRuntime]'s
 * registry holds the coordinator, which holds the run, in `attaching` and then in `HoldControl`'s runs, and so its
 * `outcome`; and the run never suspends on anything only it references. The other cancellation, a bug or a collected
 * future, detaches with a query, as a stop does, rather than as a retry WorkManager backs off: its work may be FAILED.
 */
internal suspend fun runHold(
    id: UUID,
    attempt: Int,
    withNetwork: Boolean,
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
    val run = HoldRun(id, scope, attempt, withNetwork)
    if (!coordinator.attachHold(run)) return HoldResult.RETRY
    var result = HoldResult.RETRY
    var cancelled = false
    try {
        result = when (run.outcome.await()) {
            HoldOutcome.IDLE -> HoldResult.SUCCESS
            HoldOutcome.RETRY -> HoldResult.RETRY
        }
    } catch (e: CancellationException) {
        if (isStopped()) throw e
        cancelled = true
    } catch (e: Exception) {
        result = HoldResult.RETRY
    } finally {
        val stopped = isStopped()
        coordinator.detachHold(
            run,
            stopped = stopped,
            retried = !stopped && !cancelled && result == HoldResult.RETRY,
            cancelled = !stopped && cancelled,
            stopReason = stopReason()
        )
    }
    return result
}
