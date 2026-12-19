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
package com.amplifyframework.storage.s3.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.keepAlive
import kotlinx.coroutines.flow.Flow

/**
 * A handle onto one transfer: its one result, a progress flow and ordered controls; thread-safe, no public
 * constructor. While it is referenced, `listTransfers` returns this same instance for its transfer; a pending
 * `result()` or a `progress` flow, held or collected, keeps it referenced.
 */
@ExperimentalAmplifyApi
class S3Operation<T : Any> internal constructor(private val handle: TransferHandle<T>) {
    /** Identifies the transfer: an opaque UUID string, the same after a process restart; don't parse it. */
    val transferId: String
        get() = handle.id.value

    /**
     * The latest snapshot, then each change, completing after the terminal one; conflated, so a slow collector skips
     * ahead but always gets the terminal snapshot; collected after the end, just that. Collecting doesn't count as
     * delivery: a finished uploadFile, uploadData or downloadFile result is kept until a `result()` call returns it or
     * `listTransfers` hands it out, once, for 7 days after it finished; the next cleanup of the bucket's store after
     * that removes it, unless its multipart upload's abort is still owed, which a later launch's cleanup sends first.
     */
    val progress: Flow<S3TransferProgress>
        get() = handle.progress(owner = this)

    /** The latest snapshot's state. */
    val state: S3TransferState
        get() = handle.state

    /**
     * Suspends until the transfer's one result; from the terminal snapshot on, every call returns it at once, even in a
     * cancelled coroutine. After [cancel], unless the transfer finishes first, it is a failure with
     * [AmplifyS3CancelledException]. A caller cancelled while it waits gets `CancellationException`, and the transfer
     * goes on, though a downloadData whose operation nothing else references is cancelled once the GC notices.
     */
    suspend fun result(): Result<T, AmplifyS3Exception> {
        val result = handle.result()
        // Not a tail call: this frame holds the operation while the result is pending, so the GC can't release it.
        keepAlive(this)
        return result
    }

    /**
     * Asks the transfer to pause; returns at once; `state` shows PAUSED once it has, unless it was already completing.
     * Idempotent; calls apply in call order across threads; no-op after the result.
     */
    fun pause() {
        handle.command(TransferCommand.PAUSE)
    }

    /** Asks a paused transfer to resume; returns at once; idempotent; in call order; no-op after the result. */
    fun resume() {
        handle.command(TransferCommand.RESUME)
    }

    /**
     * Asks the transfer to cancel; returns at once; unless it finishes first, `result()` is then a failure with
     * [AmplifyS3CancelledException]; idempotent; in call order; no-op after the result.
     */
    fun cancel() {
        handle.command(TransferCommand.CANCEL)
    }
}
