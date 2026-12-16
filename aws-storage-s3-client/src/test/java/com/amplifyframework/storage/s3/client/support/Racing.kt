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

import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.newFixedThreadPoolContext

/** Runs [block] with [count] threads of its own, closed afterwards, so every racer has a thread at once. */
@OptIn(DelicateCoroutinesApi::class)
internal suspend fun <R> withThreads(count: Int, block: suspend (CoroutineDispatcher) -> R): R =
    newFixedThreadPoolContext(count, "test-racer").use { block(it) }

/**
 * Runs [block] for each index below [count], each on a thread of [threads], which has at least [count]: every racer
 * waits until all have started, so their calls overlap. Returns the results by index.
 */
internal suspend fun <R> racing(threads: CoroutineDispatcher, count: Int, block: suspend (index: Int) -> R): List<R> {
    val started = AtomicInteger()
    return coroutineScope {
        List(count) { index ->
            async(threads) {
                started.incrementAndGet()
                while (started.get() < count) Thread.yield()
                block(index)
            }
        }.awaitAll()
    }
}

/** Polls [condition] on real time until it holds, for at most [timeout]; returns whether it did. */
internal fun eventually(timeout: Duration = 10.seconds, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + timeout.inWholeNanoseconds
    while (!condition()) {
        if (System.nanoTime() > deadline) return false
        Thread.sleep(1)
    }
    return true
}
