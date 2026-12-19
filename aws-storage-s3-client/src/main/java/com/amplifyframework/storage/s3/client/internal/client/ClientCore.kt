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

import android.content.Context
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.failedOperation
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The state behind one AmplifyS3Client. */
internal class ClientCore(
    /** The application context, the only one the client keeps; construction reads nothing from it. */
    val appContext: Context,
    val context: ServiceContext,
    val lifecycle: ClientLifecycle,
    val dependencies: ClientDependencies,
    /** The transfer engine the client registered its context in, whose coordinators run its transfers. */
    val runtime: TransferRuntime,
    // The client, held only to keep it reachable through each call: one the GC collects is closed (D36). Null for the
    // cores tests make without a client.
    private val owner: Any? = null
) {
    /**
     * Runs a request API: the closed check first, then [body], holding a user of the context throughout, so a close
     * meanwhile can't close the SDK clients under it (§5.16). An [AmplifyS3Exception] it throws is the failure, and
     * any other exception an [AmplifyS3UnknownException]; only a `CancellationException` propagates, and a caller
     * cancelled by the time [body] fails gets its own instead of a failure. The client stays reachable throughout, so
     * the GC can't close it under its own call (D36).
     */
    suspend fun <T> request(body: suspend () -> T): Result<T, AmplifyS3Exception> = try {
        lifecycle.checkOpen()
        // Checked once, as the call starts: a close after it doesn't cut short a call that pages or batches.
        if (!context.acquire()) throw ClientLifecycle.closedClient()
        try {
            Result.Success(body())
        } finally {
            context.release()
            keepReachable(owner)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AmplifyS3Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(e)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(unexpected(e))
    }

    /** Runs one of a request API's SDK calls in [perform], which maps its failure; logs go to the client's logger. */
    suspend fun <T> perform(action: S3Action, call: suspend () -> T): T = perform(action, dependencies.logger, call)

    /**
     * Starts a transfer API: the closed check first, then [start], holding a user of the context throughout, so an SDK
     * client it looks up before its submit is neither copied nor closed once the context is idle (§5.16). When either
     * throws, a `CancellationException` included, the API returns an operation that has already failed, its snapshot
     * showing [totalBytes], since a transfer never fails at the call. A close during [start] fails the transfer at its
     * submit instead, with the same closed error, since a submit takes a user of its own. The client stays reachable
     * until [start] returns: one its last reference let go of could otherwise be collected, and closed, between
     * [start]'s last use of it and its submit, failing a transfer it started (D36).
     */
    fun <T : Any> transfer(totalBytes: Long? = null, start: () -> S3Operation<T>): S3Operation<T> = try {
        lifecycle.checkOpen()
        if (!context.acquire()) throw ClientLifecycle.closedClient()
        try {
            start()
        } finally {
            context.release()
            keepReachable(owner)
        }
    } catch (e: AmplifyS3Exception) {
        failedOperation(e, totalBytes)
    } catch (e: Exception) {
        failedOperation(unexpected(e), totalBytes)
    }

    private fun unexpected(error: Exception) =
        AmplifyS3UnknownException("The client failed unexpectedly.", "Retry the operation.", RedactedCause(error))
}

/**
 * Keeps [value] reachable until here, on every API level: `Reference.reachabilityFence` is API 28+. A volatile write
 * of it, read back and cleared, which no compiler may drop, as ART's own fallback for the fence does.
 */
internal fun keepReachable(value: Any?) {
    if (value == null) return
    ReachabilityFence.sink = value
    if (ReachabilityFence.sink === value) ReachabilityFence.sink = null
}

private object ReachabilityFence {
    @Volatile
    var sink: Any? = null
}
