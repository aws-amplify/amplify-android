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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.support.RecordingControl
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The coordinator's view of a handle, whatever its result type: the final snapshot's state and a mismatched result. */
class HandleRefTest {
    private val upload = S3UploadResult(S3Item("public/a.txt", size = 100))
    private val running = S3TransferProgress(40, 100, S3TransferState.IN_PROGRESS)

    private fun TestScope.uploadHandle() = TransferHandle<S3UploadResult>(
        TransferId.random(),
        S3TransferProgress(0, 100, S3TransferState.WAITING),
        RecordingControl(),
        TransferDelivery(StandardTestDispatcher(testScheduler))
    )

    @Test
    fun `the final snapshot's state follows the result, at the last progress's bytes and total`() =
        runTest(timeout = 10.seconds) {
            // Given: three handles
            val completed = uploadHandle()
            val cancelled = uploadHandle()
            val failed = uploadHandle()

            // When: each finishes with another result, at 40 of 100 bytes
            HandleRef.upload(completed).finish(Result.Success(TransferValue.Upload(upload)), running).shouldBeTrue()
            HandleRef.upload(
                cancelled
            ).finish(Result.Failure(AmplifyS3CancelledException("Cancelled.", "Retry.")), running)
            HandleRef.upload(failed).finish(Result.Failure(AmplifyS3TransferException("Failed.", "Retry.")), running)

            // Then: completed, cancelled and failed, each at 40 of 100; a second finish changes nothing
            completed.snapshot shouldBe S3TransferProgress(40, 100, S3TransferState.COMPLETED)
            cancelled.snapshot shouldBe S3TransferProgress(40, 100, S3TransferState.CANCELLED)
            failed.snapshot shouldBe S3TransferProgress(40, 100, S3TransferState.FAILED)
            HandleRef.upload(completed).finish(Result.Failure(AmplifyS3TransferException("Late.", "No.")), running)
                .shouldBeFalse()
            completed.result() shouldBeSuccess upload
        }

    @Test
    fun `each handle is listed as its kind with the operation given, a downloadData's never`() =
        runTest(timeout = 10.seconds) {
            // Given: an upload's, a download's and a downloadData's handle
            val delivery = TransferDelivery(StandardTestDispatcher(testScheduler))
            val upload = HandleRef.upload(uploadHandle())
            val download = HandleRef.download(
                TransferHandle<S3DownloadResult>(TransferId.random(), running, RecordingControl(), delivery)
            )
            val data = HandleRef.data(
                TransferHandle<S3DownloadDataResult>(TransferId.random(), running, RecordingControl(), delivery)
            )

            // When: each makes a new operation, and is listed with it
            val uploadOperation = upload.newOperation()
            val downloadOperation = download.newOperation()

            // Then: an upload with that operation, onto the handle; a download likewise; never a downloadData
            upload.listedKind(uploadOperation).shouldBeInstanceOf<S3Transfer.Kind.Upload>()
                .operation shouldBeSameInstanceAs uploadOperation
            uploadOperation.transferId shouldBe upload.handle.id.value
            download.listedKind(downloadOperation).shouldBeInstanceOf<S3Transfer.Kind.Download>()
                .operation shouldBeSameInstanceAs downloadOperation
            data.listedKind(data.newOperation()).shouldBeNull()
        }

    @Test
    fun `a listing marks a result taken once, after which result() tells the control nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: two finished handles, and their controls
            val listed = RecordingControl()
            val awaited = RecordingControl()
            val delivery = TransferDelivery(StandardTestDispatcher(testScheduler))
            val first = TransferHandle<S3UploadResult>(TransferId.random(), running, listed, delivery)
            val second = TransferHandle<S3UploadResult>(TransferId.random(), running, awaited, delivery)
            listOf(first, second).forEach {
                HandleRef.upload(it).finish(Result.Success(TransferValue.Upload(upload)), running)
            }

            // When: a listing marks the first taken, twice, and then result() is called on it; the second's result()
            // comes first, then a listing marks it
            val marked = listOf(HandleRef.upload(first).markTaken(), HandleRef.upload(first).markTaken())
            first.result() shouldBeSuccess upload
            second.result() shouldBeSuccess upload
            val markedLate = HandleRef.upload(second).markTaken()

            // Then: the first mark took it and the second didn't; its result() told its control nothing; the second's
            // result() told its control, and the listing's mark found it taken; both read taken (D35)
            marked shouldBe listOf(true, false)
            listed.taken.shouldBeEmpty()
            awaited.taken shouldBe listOf(second.id)
            markedLate.shouldBeFalse()
            HandleRef.upload(first).taken.shouldBeTrue()
            HandleRef.upload(second).taken.shouldBeTrue()
        }

    @Test
    fun `a result of another kind than the handle's fails it, a machine's bug`() = runTest(timeout = 10.seconds) {
        // Given
        val handle = uploadHandle()

        // When: a downloadData value reaches an upload's handle
        val data = S3DownloadDataResult(S3Item("public/a.txt"), ByteArray(1))
        HandleRef.upload(handle).finish(Result.Success(TransferValue.Data(data)), running)

        // Then
        handle.snapshot.state shouldBe S3TransferState.FAILED
        handle.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
            "The transfer finished with a result of another kind."
    }
}
