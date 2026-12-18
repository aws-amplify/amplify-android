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

import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import java.io.IOException

/** The errors a coordinator fails a transfer with itself; none names a key or a path, and a cause is redacted. */
internal object CoordinatorErrors {
    /**
     * A second transfer with an ID in use, which a random UUID makes impossible; its handle fails, not the first's, and
     * its result is its own, though commands its operation sent before the refusal reach the first.
     */
    fun duplicateTransfer() = AmplifyS3UnknownException(
        "The transfer could not start because another transfer has its ID.",
        "Start the transfer again."
    )

    /** A transfer submitted after its coordinator stopped, which only tests do. */
    fun stopped() = AmplifyS3UnknownException(
        "The transfer could not start because this bucket's transfers have stopped.",
        "Start the transfer again."
    )

    /** A bug in the coordinator or the transfer's machine, which ends only that transfer. */
    fun defect(error: Throwable) = AmplifyS3UnknownException(
        "The transfer failed because of an internal error.",
        "Start the transfer again; if this happens again, report it with the error's cause.",
        RedactedCause(error)
    )

    /** A throwable an effect didn't expect, such as an `Error` from the app's identity ID provider. */
    fun unexpected(error: Throwable) = AmplifyS3UnknownException(
        "The transfer's work failed unexpectedly.",
        "Retry the transfer.",
        RedactedCause(error)
    )

    /** A download's sink that couldn't be cut or made durable, such as a file on storage gone read-only. */
    fun sinkFailed(error: IOException) = AmplifyS3LocalFileException(
        "The downloaded file could not be written.",
        "Check that the app can write to the file's folder and that the device has free storage, then start the " +
            "download again.",
        RedactedCause(error)
    )

    /** An effect's job that ended cancelled without the coordinator cancelling it; an attempt's is a foreign cancel. */
    fun interrupted() = AmplifyS3UnknownException(
        "The transfer's work was cancelled unexpectedly.",
        "Retry the transfer."
    )

    /** A machine's result of another kind than its operation's, a bug. */
    fun mismatchedResult() = AmplifyS3UnknownException(
        "The transfer finished with a result of another kind.",
        "Start the transfer again; if this happens again, report it."
    )

    /** A persisted transfer refused before it started, since WorkManager's `getInstance` threw [error] (D53, Q23). */
    fun workManagerUnavailable(error: Throwable) = workManagerError(error, then = "start the transfer again")

    /** A listTransfers call refused, as its bucket's persisted transfers are, since `getInstance` threw [error] (D53). */
    fun workManagerUnavailableToList(error: Throwable) = workManagerError(error, then = "list the transfers again")

    /**
     * A listTransfers call while its bucket's transfer store can't be read, as before the device's first unlock (D37):
     * the store's own text, which names no key or path, and its redacted cause. The SQLite store retries a locked
     * user's open at the first call after the unlock, and any other failed open only 30 s after it.
     */
    fun storeOutOfReach(error: AmplifyS3TransferException) = AmplifyS3TransferException(
        error.message ?: "The transfer store can't be read now.",
        "Call listTransfers again later, such as once the device is unlocked or after half a minute.",
        error.cause
    )

    /** A bug in listing the transfers, which fails that call alone. */
    fun listDefect(error: Throwable) = AmplifyS3UnknownException(
        "The transfers could not be listed because of an internal error.",
        "Call listTransfers again; if this happens again, report it with the error's cause.",
        RedactedCause(error)
    )

    private fun workManagerError(error: Throwable, then: String) = AmplifyS3ConfigurationException(
        "WorkManager is not initialized: saved transfers can't continue in the background without it.",
        "Let WorkManager's initializer run, or call WorkManager.initialize in Application.onCreate, or implement " +
            "Configuration.Provider in your Application; then $then.",
        RedactedCause(error)
    )
}
