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

import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Runs one SDK call for an API with a fresh [CredentialsRecorder] in its context, and turns what it throws into an
 * [AmplifyS3Exception]: a failure of the app's credentials provider is [AmplifyS3CredentialsException], with what the
 * provider threw as the cause; until the error mapper lands, anything else is [AmplifyS3UnknownException], with a
 * redacted cause. An [AmplifyS3Exception] and a `CancellationException` pass through. A call that fails once its
 * caller is cancelled, whatever it throws, ends in the caller's `CancellationException`, as in Swift.
 *
 * @param action A fixed phrase that reads after "could not", such as "get the object's properties"; it never holds a
 *   key, a path or an identity ID.
 */
internal suspend fun <T> perform(action: String, call: suspend () -> T): T {
    val recorder = CredentialsRecorder()
    try {
        return withContext(recorder) { call() }
    } catch (e: CancellationException) {
        // The error mapper decides whether a provider's own CancellationException, its caller still active, is a
        // credentials failure, as the API review answers.
        throw e
    } catch (e: AmplifyS3Exception) {
        currentCoroutineContext().ensureActive()
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val providerFailure = recorder.lastFailure
        if (providerFailure != null) {
            throw AmplifyS3CredentialsException(
                "The credentials provider could not provide credentials.",
                "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw.",
                providerFailure
            )
        }
        throw AmplifyS3UnknownException("The client could not $action.", "Retry the operation.", RedactedCause(e))
    }
}
