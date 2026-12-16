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
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectResponse
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.Test
import org.junit.runner.RunWith

/**
 * remove against the test backend's bucket, signed as the guest: an object s3Client stored, and a key that never
 * existed. Every key a test removes is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class RemoveInstrumentationTest : S3DeviceTestBase() {
    /** remove deletes an object that s3Client.putObject stored, so getProperties no longer finds it. */
    @Test
    fun removeDeletesTheObject() = deviceTest {
        // Given: an object stored with s3Client.putObject under a new prefix, which getProperties finds
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("remove.txt")
        val path = S3Path.fromString(key)

        val (stored, item, after) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, "remove deletes this object.".encodeToByteArray())
            client.getProperties(path).valueOrFail().path shouldBe key

            // When
            val item = client.remove(path).valueOrFail()

            Triple(stored, item, client.getProperties(path).errorOrFail<AmplifyS3NotFoundException>())
        }

        // Then: the item has the key and no field S3's DELETE response doesn't fill, and the version ID that D31 gives
        // for the bucket's versioning, which the upload's shows; getProperties then gets a 404 with the SDK's NotFound
        // code
        item shouldBe S3Item(key, versionId = item.versionId)
        when (stored.versionId) {
            // No versioning: none; or versioning suspended, if S3 sent the upload no ID: the string "null"
            null -> item.versionId shouldBeIn listOf(null, "null")
            // Versioning suspended: the string "null", as the upload's
            "null" -> item.versionId shouldBe "null"
            // Versioning on: the delete marker's own ID, not the upload's
            else -> item.versionId.shouldNotBeNull() shouldNotBe stored.versionId
        }
        after.statusCode shouldBe 404
        after.s3ErrorCode shouldBe "NotFound"
    }

    /** Removing a key that never existed succeeds: S3 answers it as it answers a key it removed. */
    @Test
    fun removingAKeyThatNeverExistedSucceeds() = deviceTest {
        // Given: a key under a new prefix, with nothing stored there
        val client = IntegClients.client()
        val key = TestPrefix.create().key("never-existed.txt")
        val path = S3Path.fromString(key)

        // When
        val item = client.remove(path).valueOrFail()

        // Then: the item has the key and no field S3's DELETE response doesn't fill, and getProperties still gets a
        // 404; in a bucket without versioning the DELETE stored nothing, so there is nothing to clean up
        item shouldBe S3Item(key, versionId = item.versionId)
        client.getProperties(path).errorOrFail<AmplifyS3NotFoundException>().statusCode shouldBe 404
    }

    // Stores [data] at [key] as "text/plain", as the guest.
    private suspend fun S3Client.put(bucket: String, key: String, data: ByteArray): PutObjectResponse = putObject {
        this.bucket = bucket
        this.key = key
        body = ByteStream.fromBytes(data)
        contentType = "text/plain"
    }
}
