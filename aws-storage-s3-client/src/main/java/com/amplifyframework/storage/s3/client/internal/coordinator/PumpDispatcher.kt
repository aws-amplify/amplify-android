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

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/**
 * A coordinator's pump: [lane]'s tasks, each run with the pump marker set, so a check tells pump code from the rest of
 * a thread's work, even when one test dispatcher runs everything (§7 rule 4). It always dispatches, so nothing resumes
 * inline on it; it has no clock of its own, so nothing on it may delay.
 */
internal class PumpDispatcher(private val lane: CoroutineDispatcher) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        lane.dispatch(context, Marked(block))
    }

    private class Marked(private val block: Runnable) : Runnable {
        override fun run() {
            val outer = marker.get()
            marker.set(true)
            try {
                block.run()
            } finally {
                marker.set(outer)
            }
        }
    }

    companion object {
        private val marker = ThreadLocal<Boolean?>()

        /** Whether the calling code runs in a pump's task. */
        val isCurrent: Boolean
            get() = marker.get() == true

        /** Throws unless called in a pump's task: apply, settle and every machine method run only there. */
        fun checkCurrent() = check(isCurrent) { "Transfer engine code ran off its coordinator's pump." }
    }
}
