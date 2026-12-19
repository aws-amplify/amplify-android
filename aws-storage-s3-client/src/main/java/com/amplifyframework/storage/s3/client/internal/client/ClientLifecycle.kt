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

import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException

/**
 * Whether a client is open. [close] detaches it for good (D38): every API then fails first with [closedClient], while
 * the calls and transfers it admitted run on with its [context]. The state is the context's closed bit, so the word
 * that admits transfers, calls and binds is the only one that decides (§5.16).
 */
internal class ClientLifecycle(private val context: ServiceContext) {
    /** Every API's first step, before any other check: throws [closedClient] once [close] has run. */
    fun checkOpen() {
        if (context.isClosed) throw closedClient()
    }

    /** Closes the client: idempotent, thread-safe and non-blocking; it waits for no call or transfer. */
    fun close() {
        context.close()
    }

    companion object {
        /** What every API fails with once its client is closed, sending nothing and asking no provider. */
        fun closedClient() = AmplifyS3ConfigurationException(
            "This AmplifyS3Client is closed.",
            "Create a new AmplifyS3Client, and use it instead of this one."
        )
    }
}
