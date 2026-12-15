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
package com.amplifyframework.storage.s3.client.support

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A point that code under test waits at without seeing a cancellation, as a provider that can't be cancelled does,
 * until [endWhenCancelled] has cancelled the caller. One use only.
 */
internal class CancellationGate {
    private val reached = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()

    /** Waits, ignoring cancellation, until [endWhenCancelled] has cancelled the caller. */
    suspend fun pass() {
        reached.complete(Unit)
        withContext(NonCancellable) { opened.await() }
    }

    /**
     * Runs [body] in a new child of [scope], cancels it once [body] waits in [pass], then opens the gate; returns what
     * [body] then threw, or null if it returned.
     */
    suspend fun endWhenCancelled(scope: CoroutineScope, body: suspend () -> Unit): Throwable? {
        var thrown: Throwable? = null
        val caller = scope.launch {
            try {
                body()
            } catch (e: Throwable) {
                thrown = e
            }
        }
        reached.await()
        caller.cancel()
        opened.complete(Unit)
        caller.join()
        return thrown
    }
}
