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

import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * close() against the test backend's bucket, signed as the guest, on the SDK's own engine: a closed client's calls fail
 * before they send, while s3Client, whose engine the client's own SDK clients shared, keeps working once they have
 * closed. Every object a test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class CloseInstrumentationTest : S3DeviceTestBase() {
    /**
     * A closed client's getProperties fails closed; once its own SDK clients have closed, s3Client still reads, then
     * lists and removes, the object.
     */
    @Test
    fun closeFailsTheClientsCallsAndLeavesS3ClientWorking() = deviceTest {
        // Given: an object stored with s3Client under a new prefix, which the client reads once
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("close.txt")
        val data = "close() leaves s3Client working.".encodeToByteArray()

        val (error, size) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.putObject {
                this.bucket = bucket
                this.key = key
                body = ByteStream.fromBytes(data)
            }
            client.getProperties(S3Path.fromString(key)).valueOrFail().size shouldBe data.size.toLong()

            // When: the client is closed twice, and asked again
            client.close()
            client.close()
            val error = client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3ConfigurationException>()

            // And: once the client's own SDK clients have closed on its I/O lane, s3Client reads the object; the
            // cleanup then lists and removes it through s3Client too
            withTimeoutOrNull(Await.DEFAULT_TIMEOUT) { client.core.context.clients.awaitClosed() }
                ?: throw AssertionError("The closed client's SDK clients didn't close.")
            error to client.s3Client.headObject {
                this.bucket = bucket
                this.key = key
            }.contentLength
        }

        // Then: the closed client's call failed closed, with no cause, and s3Client read the object's size
        error.message shouldBe "This AmplifyS3Client is closed."
        error.recoverySuggestion shouldBe "Create a new AmplifyS3Client, and use it instead of this one."
        error.cause.shouldBeNull()
        size shouldBe data.size.toLong()
    }
}
