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
    val runtime: TransferRuntime
) {
    /**
     * Runs a request API: the closed check first, then [body]. An [AmplifyS3Exception] it throws is the failure, and
     * any other exception an [AmplifyS3UnknownException]; only a `CancellationException` propagates, and a caller
     * cancelled by the time [body] fails gets its own instead of a failure.
     */
    suspend fun <T> request(body: suspend () -> T): Result<T, AmplifyS3Exception> = try {
        lifecycle.checkOpen()
        Result.Success(body())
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
     * Starts a transfer API: the closed check first, then [start]. When either throws, a `CancellationException`
     * included, the API returns an operation that has already failed, its snapshot showing [totalBytes], since a
     * transfer never fails at the call.
     */
    fun <T : Any> transfer(totalBytes: Long? = null, start: () -> S3Operation<T>): S3Operation<T> = try {
        lifecycle.checkOpen()
        start()
    } catch (e: AmplifyS3Exception) {
        failedOperation(e, totalBytes)
    } catch (e: Exception) {
        failedOperation(unexpected(e), totalBytes)
    }

    private fun unexpected(error: Exception) =
        AmplifyS3UnknownException("The client failed unexpectedly.", "Retry the operation.", RedactedCause(error))
}
