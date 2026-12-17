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
package com.amplifyframework.storage.s3.client.internal

import com.amplifyframework.storage.s3.client.S3Operation
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * How a coordinator learns that the app let go of a transfer's operation (D36): it tracks each operation weakly and
 * polls for the ones released. One per coordinator: [poll] drains every release, so a shared queue would hand one
 * scope's releases to another. A pending `result()` or a progress flow, held or collected, keeps an operation (G8).
 */
internal interface ReleaseQueue {
    /**
     * Whether a release can come with no input to its coordinator, as a collection does: the coordinator then also
     * polls every 10 s while a transfer that isn't persisted runs (D36).
     */
    val needsTimedPoll: Boolean

    /** Tracks [operation], transfer [id]'s; keep the returned reference, since a dropped one is never reported. */
    fun track(id: TransferId, operation: S3Operation<*>): OperationRef

    /** The transfers whose tracked operation was released since the last call, each once; never blocks. */
    fun poll(): List<TransferId>
}

/** A weak link to a transfer's operation: the same instance until it is released, then null. Read it once. */
internal interface OperationRef {
    val id: TransferId

    fun get(): S3Operation<*>?
}

/** The JVM's release queue: an operation is reported once the GC has collected it, which is GC-timed. */
internal class GcReleaseQueue : ReleaseQueue {
    private val queue = ReferenceQueue<S3Operation<*>>()

    // The GC collects with no input to the coordinator.
    override val needsTimedPoll: Boolean
        get() = true

    override fun track(id: TransferId, operation: S3Operation<*>): OperationRef = Tracked(id, operation, queue)

    override fun poll(): List<TransferId> = buildList {
        while (true) {
            val released = queue.poll() as? Tracked ?: break
            add(released.id)
        }
    }

    // The JVM enqueues only a reference that is itself still reachable, hence "keep the returned reference".
    private class Tracked(
        override val id: TransferId,
        operation: S3Operation<*>,
        queue: ReferenceQueue<S3Operation<*>>
    ) : WeakReference<S3Operation<*>>(operation, queue), OperationRef
}
