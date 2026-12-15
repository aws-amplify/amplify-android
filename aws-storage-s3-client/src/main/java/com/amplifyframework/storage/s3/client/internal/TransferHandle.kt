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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.transformWhile

// PR 01's handle can only be one that has already failed (Swift's init(failedWith:)); PR 15 adds the live one.
internal class TransferHandle<T : Any> private constructor(
    val id: String,
    private val outcome: Result<T, AmplifyS3Exception>,
    snapshot: S3TransferProgress
) {
    private val snapshots = MutableStateFlow(snapshot)

    val state: S3TransferState get() = snapshots.value.state

    val progress: Flow<S3TransferProgress> = snapshots.transformWhile {
        emit(it)
        it.state != S3TransferState.COMPLETED &&
            it.state != S3TransferState.FAILED &&
            it.state != S3TransferState.CANCELLED
    }

    @Suppress("RedundantSuspendModifier")
    suspend fun result(): Result<T, AmplifyS3Exception> = outcome

    fun pause() = Unit
    fun resume() = Unit
    fun cancel() = Unit

    companion object {
        fun <T : Any> failed(error: AmplifyS3Exception, totalBytes: Long?) = TransferHandle<T>(
            id = UUID.randomUUID().toString(),
            outcome = Result.Failure(error),
            snapshot = S3TransferProgress(0, totalBytes, S3TransferState.FAILED)
        )
    }
}

internal fun <T : Any> failedOperation(error: AmplifyS3Exception, totalBytes: Long? = null) =
    S3Operation(TransferHandle.failed<T>(error, totalBytes))
