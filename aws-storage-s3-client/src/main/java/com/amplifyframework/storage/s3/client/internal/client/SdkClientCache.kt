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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.withConfig
import aws.smithy.kotlin.runtime.client.LogMode
import com.amplifyframework.storage.s3.client.internal.transport.TransferProgressInterceptor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One client's SDK clients, one per region and acceleration setting, and one transfer client per pair too: [root], a
 * copy of `s3Client` made in the constructor, for the default region without acceleration, and a copy of [root] for
 * each other request pair, and for each transfer pair, made on first use. Request copies keep `configureClient`'s
 * settings; transfer copies replace its retry strategy, its attempt and call timeouts and its body logging. All keep
 * the user-agent interceptor, and share the engine, the credentials and the learned clock skew; none is `s3Client`, so
 * closing `s3Client` breaks none of them.
 */
internal class SdkClientCache(
    private val root: S3Client,
    defaultRegion: String,
    // A test seam, as copy is: the client always copies transfer clients with transferCopyOf.
    private val transferCopy: (root: S3Client, region: String, accelerate: Boolean) -> S3Client = ::transferCopyOf,
    // A test seam: tests count or hold the copies; the client always copies with copyOf.
    private val copy: (root: S3Client, region: String, accelerate: Boolean) -> S3Client = ::copyOf
) {
    private data class Key(val region: String, val accelerate: Boolean, val transfer: Boolean)

    private val lock = ReentrantLock()
    private val clients = hashMapOf(Key(defaultRegion, accelerate = false, transfer = false) to root)

    /** The client for [region], with acceleration or without; every call for one pair returns one instance. */
    fun client(region: String, accelerate: Boolean): S3Client = lookup(Key(region, accelerate, transfer = false))

    /**
     * The transfer client for [region], with acceleration or without (D41): one attempt per call, since the retry
     * policy is the transfers' only budget, and the progress interceptor; every call for one pair returns one instance.
     */
    fun transferClient(region: String, accelerate: Boolean): S3Client = lookup(Key(region, accelerate, transfer = true))

    private fun lookup(key: Key): S3Client {
        lock.withLock { clients[key] }?.let { return it }
        // Made outside the lock, which guards only the map; when two first calls race, the first stored wins and the
        // other copy is closed at once, so it holds no share of the engine.
        val made = if (key.transfer) {
            transferCopy(root, key.region, key.accelerate)
        } else {
            copy(root, key.region, key.accelerate)
        }
        val stored = lock.withLock { clients.getOrPut(key) { made } }
        if (stored !== made) made.close()
        return stored
    }

    private companion object {
        fun copyOf(root: S3Client, region: String, accelerate: Boolean): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = accelerate
        }

        // configureClient's retries and timeouts stay with the request copies: a transfer retries by the engine's
        // policy (D8, D41), and its stall watchdog and the engine's socket timeouts bound a part a request's timeout
        // would cut. Body logging would read a counted body whole before OkHttp sends it, and a download's into memory.
        fun transferCopyOf(root: S3Client, region: String, accelerate: Boolean): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = accelerate
            retryStrategy { maxAttempts = 1 }
            attemptTimeout = null
            callTimeout = null
            logMode = logMode?.withoutBodies()
            interceptors += TransferProgressInterceptor
        }

        // Headers only, where configureClient asked for bodies too.
        fun LogMode.withoutBodies(): LogMode {
            var mode = this
            if (isEnabled(LogMode.LogRequestWithBody)) mode = mode - LogMode.LogRequestWithBody + LogMode.LogRequest
            if (isEnabled(LogMode.LogResponseWithBody)) mode = mode - LogMode.LogResponseWithBody + LogMode.LogResponse
            return mode
        }
    }
}
