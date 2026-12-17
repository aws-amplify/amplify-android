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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.policy.NEVER
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A coordinator's one wake (§5.19): a coroutine on [dispatcher] that sleeps on [clock] until the deadline it is armed
 * for, then sends a tick of its generation, at the time it reads once it runs on [dispatcher] again, as Swift's wake
 * task reads it on the cooperative pool. A busy dispatcher can so make a tick late, which delays a stall or a backoff
 * and never brings one early. It is armed again only for an earlier deadline; the one it replaces is cancelled, so its
 * sleep sends nothing (SW-C3), and a tick of another generation is stale. Confined to the pump, but for its coroutine,
 * in [scope], which a stop cancels.
 */
internal class Wake(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val clock: EngineClock,
    private val send: (generation: Long, now: Long) -> Unit
) {
    /** The deadline it sleeps until; null while it sleeps for none. */
    var deadline: Long? = null
        private set

    /** The generation it was last armed as; a tick of any other is stale. */
    var generation = 0L
        private set

    /** The ticks it was given, for tests. */
    var ticks = 0L
        private set

    /** The stale ones among them, for tests. */
    var staleTicks = 0L
        private set

    private var job: Job? = null

    /** Arms it for [at], unless it sleeps for that or an earlier deadline; [NEVER] arms nothing. */
    fun armFor(at: Long) {
        val armed = deadline
        if (at == NEVER || (armed != null && armed <= at)) return
        job?.cancel()
        val armedAs = ++generation
        deadline = at
        job = scope.launch(dispatcher) {
            clock.sleepUntil(at)
            send(armedAs, clock.now())
        }
    }

    /** Whether a tick of [generation] is its armed one's: if so, it sleeps for nothing now, until armed again. */
    fun accept(generation: Long): Boolean {
        ticks += 1
        if (generation != this.generation || deadline == null) {
            staleTicks += 1
            return false
        }
        // A test's tick can come before the sleep ends; that sleep must send nothing more.
        job?.cancel()
        job = null
        deadline = null
        return true
    }
}
