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
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3UploadFileOptions
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.RandomAccessFile
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What uploadFile does with a file above the threshold until multipart uploads land; that PR deletes this file. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadShellTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a file over the threshold fails as not implemented, resolving, sending and saving nothing`() =
        engineTest { engine ->
            // Given: a client whose threshold is 100 bytes, with a file of 101 bytes and one with SSE; and one with the
            // default 5 MiB threshold, with a sparse file of 5 MiB and one byte
            val hundredBytes = AmplifyS3ClientOptions { multipartUploadThreshold = 100 }
            val small = testClient(options = hundredBytes, runtime = engine.runtime)
            val default = testClient(runtime = engine.runtime)
            val over = File(folder.root, "over.bin").apply { writeBytes(ByteArray(101)) }
            val large = File(folder.root, "large.bin").apply {
                RandomAccessFile(this, "rw").use { it.setLength(5L * 1024 * 1024 + 1) }
            }
            val path = S3Path.fromIdentityId { "private/$it/photo.jpg" }
            val cases = listOf(
                "101 bytes" to small.uploadFile(path, over),
                "101 bytes with SSE" to small.uploadFile(
                    path,
                    over,
                    S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.AES256 }
                ),
                "5 MiB and a byte" to default.uploadFile(path, large)
            )

            cases.forEach { (name, operation) ->
                withClue(name) {
                    // When
                    val error = operation.result().shouldBeFailure().error

                    // Then: multipart uploads aren't implemented yet; the path, which no provider could resolve, was
                    // never resolved
                    error.shouldBeInstanceOf<AmplifyS3UnknownException>()
                    error.message shouldBe "multipart uploads is not implemented yet."
                    error.recoverySuggestion shouldBe "Do not use this API until it is implemented."
                }
            }
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }
}
