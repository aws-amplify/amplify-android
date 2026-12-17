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

import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.collections.Attributes
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.credentials.toSmithyProvider
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * The app's credentials provider as the client's SDK clients see it: it throws what the provider throws, unchanged, so
 * `s3Client` callers see their own provider's errors, and records each call's outcome in the calling coroutine's
 * [CredentialsRecorder], when [perform] has set one. A `CancellationException` that ends a call whose coroutine was
 * cancelled, by the caller or by the SDK's attempt or call timeout, isn't the provider's failure.
 */
internal class RecordingCredentialsProvider(provider: AwsCredentialsProvider<AwsCredentials>) : CredentialsProvider {
    private val delegate = provider.toSmithyProvider()

    override suspend fun resolve(attributes: Attributes): Credentials {
        val recorder = currentCoroutineContext()[CredentialsRecorder]
        val credentials = try {
            delegate.resolve(attributes)
        } catch (failure: Throwable) {
            recorder?.lastFailure =
                failure.takeUnless { it is CancellationException && !currentCoroutineContext().isActive }
            throw failure
        }
        recorder?.lastFailure = null
        return credentials
    }
}

/**
 * What the credentials provider threw in its last call during one [perform] call; null if that call succeeded or its
 * coroutine was cancelled.
 */
internal class CredentialsRecorder : AbstractCoroutineContextElement(CredentialsRecorder) {
    @Volatile
    var lastFailure: Throwable? = null

    companion object Key : CoroutineContext.Key<CredentialsRecorder>
}
