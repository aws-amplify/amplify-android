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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One client's SDK clients for its own requests, one per region and acceleration setting: [root], a copy of
 * `s3Client` made in the constructor, for the default region without acceleration, and a copy of [root] for each other
 * pair, made on first use. Copies keep `configureClient`'s settings and the user-agent interceptor, and share the
 * engine and credentials; none is `s3Client`, so closing `s3Client` breaks none of them.
 */
internal class SdkClientCache(
    private val root: S3Client,
    defaultRegion: String,
    // A test seam: tests count or hold the copies; the client always copies with copyOf.
    private val copy: (root: S3Client, region: String, accelerate: Boolean) -> S3Client = ::copyOf
) {
    private data class Key(val region: String, val accelerate: Boolean)

    private val lock = ReentrantLock()
    private val clients = hashMapOf(Key(defaultRegion, accelerate = false) to root)

    /** The client for [region], with acceleration or without; every call for one pair returns one instance. */
    fun client(region: String, accelerate: Boolean): S3Client {
        val key = Key(region, accelerate)
        lock.withLock { clients[key] }?.let { return it }
        // Made outside the lock, which guards only the map; when two first calls race, the first stored wins and the
        // other copy is closed at once, so it holds no share of the engine.
        val made = copy(root, region, accelerate)
        val stored = lock.withLock { clients.getOrPut(key) { made } }
        if (stored !== made) made.close()
        return stored
    }

    private companion object {
        fun copyOf(root: S3Client, region: String, accelerate: Boolean): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = accelerate
        }
    }
}
