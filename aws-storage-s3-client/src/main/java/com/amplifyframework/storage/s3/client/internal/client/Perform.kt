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

import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Runs one SDK call for an API with a fresh [CredentialsRecorder] in its context, and turns what it throws into an
 * [AmplifyS3Exception] with [S3ErrorMapper], logging each failure at debug level, never with a key.
 * - A caller cancelled by the time the call fails gets its own `CancellationException`, whatever the call threw, as in
 *   Swift; the failure that hides is logged.
 * - A failure of the app's credentials provider in its last call is [AmplifyS3CredentialsException], with what it
 *   threw as the cause, whatever the call then threw, as in Swift; that includes its own `CancellationException`
 *   while the coroutine that called it was active, but not one from that coroutine's cancellation, such as the SDK's
 *   attempt or call timeout.
 * - Any other `CancellationException` is rethrown.
 */
internal suspend fun <T> perform(action: S3Action, logger: Logger, call: suspend () -> T): T {
    val recorder = CredentialsRecorder()
    try {
        return withContext(recorder) { call() }
    } catch (e: Exception) {
        val context = currentCoroutineContext()
        if (!context.isActive) {
            if (e is CancellationException) throw e
            logger.debug {
                val hidden = S3ErrorMapper.map(e, action, recorder.lastFailure)
                "Could not ${action.phrase}: cancelled, after ${S3ErrorMapper.describe(hidden)}."
            }
            context.ensureActive()
        }
        val mapped = S3ErrorMapper.map(e, action, recorder.lastFailure)
        logger.debug { "Could not ${action.phrase}: ${S3ErrorMapper.describe(mapped)}." }
        throw mapped
    }
}
