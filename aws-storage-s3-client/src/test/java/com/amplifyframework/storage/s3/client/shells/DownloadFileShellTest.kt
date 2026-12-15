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
package com.amplifyframework.storage.s3.client.shells

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What downloadFile does until its PR implements it; that PR deletes this file. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadFileShellTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `downloadFile returns an operation that already failed as not implemented, and sends nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose requests would reach the engine
            val engine = CapturingHttpEngine()
            val client = testClient(engine = engine)

            // When
            val operation = client.downloadFile(S3Path.fromString("public/photo.jpg"), File("/tmp/photo.jpg"))

            // Then: one FAILED snapshot at 0 bytes, and the result at once
            val error = operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
            error.message shouldBe "downloadFile is not implemented yet."
            error.recoverySuggestion shouldBe "Do not use this API until it is implemented."
            operation.progress.toList() shouldBe listOf(S3TransferProgress(0, null, S3TransferState.FAILED))
            engine.requests.shouldBeEmpty()
        }
}
