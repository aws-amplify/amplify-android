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
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import kotlinx.coroutines.flow.Flow

/**
 * A handle onto one transfer: its one result, a progress flow and ordered controls; thread-safe, no public
 * constructor. While it is referenced, `listTransfers` returns this same instance for its transfer.
 */
@ExperimentalAmplifyApi
class S3Operation<T : Any> internal constructor(private val handle: TransferHandle<T>) {
    /** Identifies the transfer: an opaque UUID string, the same after a process restart; don't parse it. */
    val transferId: String
        get() = handle.id

    /**
     * The latest snapshot, then each change, completing after the terminal one; conflated, so a slow collector skips
     * ahead but always gets the terminal snapshot; collected after the end, just that. Collecting doesn't count as
     * delivery: a finished transfer's result is kept, for at most 7 days, until a `result()` call returns it or
     * `listTransfers` hands it out, once.
     */
    val progress: Flow<S3TransferProgress>
        get() = handle.progress

    /** The latest snapshot's state. */
    val state: S3TransferState
        get() = handle.state

    /**
     * Suspends until the transfer's one result; once known, every call returns it at once. After [cancel], unless the
     * transfer finishes first, it is a failure with [AmplifyS3CancelledException]; a cancelled caller gets
     * `CancellationException` and the transfer goes on.
     */
    suspend fun result(): Result<T, AmplifyS3Exception> = handle.result()

    /**
     * Asks the transfer to pause; returns at once; `state` shows PAUSED once it has, unless it was already completing.
     * Idempotent; calls apply in call order across threads; no-op after the result.
     */
    fun pause() = handle.pause()

    /** Asks a paused transfer to resume; returns at once; idempotent; in call order; no-op after the result. */
    fun resume() = handle.resume()

    /**
     * Asks the transfer to cancel; returns at once; unless it finishes first, `result()` is then a failure with
     * [AmplifyS3CancelledException]; idempotent; in call order; no-op after the result.
     */
    fun cancel() = handle.cancel()
}
