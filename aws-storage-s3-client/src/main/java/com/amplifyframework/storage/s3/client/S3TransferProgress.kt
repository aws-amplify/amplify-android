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

/** Where a transfer is in its life. May gain values in a minor release: give a `when` over it an `else` branch. */
@ExperimentalAmplifyApi
enum class S3TransferState {
    /**
     * No request of it is being sent: waiting for its turn, its local file to be checked or staged, a network, the
     * identity ID, a retry or a worker, or between parts. Credentials are resolved while a request is sent, which is
     * `IN_PROGRESS`.
     */
    WAITING,

    /** A request of it was sent, which may not have moved a byte yet; or every byte has moved, and it is finishing. */
    IN_PROGRESS,

    /** Paused by [S3Operation.pause]. */
    PAUSED,

    /** Finished with a result. */
    COMPLETED,

    /** Finished with an error. */
    FAILED,

    /** Stopped by [S3Operation.cancel]. */
    CANCELLED
}

/** A snapshot of a transfer's progress. */
@ExperimentalAmplifyApi
data class S3TransferProgress(
    /** Bytes moved so far; never decreases on one operation, also across a pause or a retry. */
    val transferredBytes: Long,
    /** The transfer's size in bytes; null while unknown. */
    val totalBytes: Long?,
    /** The transfer's state. */
    val state: S3TransferState
) {
    /**
     * 1 once the transfer has completed, as an empty one does at 0 of 0 bytes; before that, `transferredBytes /
     * totalBytes`, clamped to 1, and null while the total is unknown or 0.
     */
    val fractionCompleted: Double?
        get() = if (state == S3TransferState.COMPLETED) {
            1.0
        } else {
            totalBytes?.takeIf { it > 0 }?.let { minOf(1.0, transferredBytes.toDouble() / it) }
        }
}
