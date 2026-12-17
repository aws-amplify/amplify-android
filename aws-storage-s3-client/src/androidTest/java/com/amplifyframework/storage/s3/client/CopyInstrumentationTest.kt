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
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.PutObjectResponse
import aws.sdk.kotlin.services.s3.putObject
import aws.sdk.kotlin.services.s3.withConfig
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * copy against the test backend's buckets, signed as the guest: a key the copy source has to escape, a missing source,
 * and a second bucket, which only a configuration that lists one has. Every object a test stores is under its own
 * TestPrefix, in each bucket it uses.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class CopyInstrumentationTest : S3DeviceTestBase() {
    /** What one copy test reads back: the source's upload, the copy's item, and what S3 then has. */
    private class Copied(
        val stored: PutObjectResponse,
        val item: S3Item,
        val copy: S3Item,
        val copyBytes: ByteArray?,
        val source: S3Item
    )

    /**
     * A key with characters the copy source has to escape is copied as given, which shows that S3 decodes the header
     * once: the copy has the source's bytes, size, content type and metadata, and the source stays.
     */
    @Test
    fun copyKeepsAKeyThatNeedsEscaping() = deviceTest {
        // Given: an object stored with s3Client.putObject under a new prefix, with a content type and two metadata
        // entries, at a key with a space, "+", "#", a literal "%20", "?", an é and an emoji
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val name = "a b+c#d%20e?f \u00E9\uD83D\uDE00.txt"
        val source = prefix.key(name)
        val destination = prefix.key("copy of $name")
        val data = "copy reads this object on the server side.".encodeToByteArray()
        val metadata = mapOf("color" to "blue", "camera-model" to "X100")

        val copied = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, source, data, metadata)

            // When
            val item = client.copy(S3Path.fromString(source), S3Path.fromString(destination)).valueOrFail()

            Copied(
                stored,
                item,
                client.getProperties(S3Path.fromString(destination)).valueOrFail(),
                client.s3Client.read(bucket, destination),
                client.getProperties(S3Path.fromString(source)).valueOrFail()
            )
        }

        // Then: the item has the destination key, an ETag and a date within an hour of the device's clock; the copy
        // has the source's size, content type, metadata and bytes, and the item's ETag and version ID; the source is
        // still there, with its upload's ETag
        val item = copied.item
        item.path shouldBe destination
        item.eTag.shouldNotBeNull()
        val now = Instant.fromEpochMilliseconds(System.currentTimeMillis())
        (now - item.lastModified.shouldNotBeNull()).absoluteValue shouldBeLessThan 1.hours
        copied.copy.size shouldBe data.size.toLong()
        copied.copy.contentType shouldBe "text/plain"
        copied.copy.metadata shouldBe metadata
        copied.copy.eTag shouldBe item.eTag
        copied.copy.versionId shouldBe item.versionId
        copied.copyBytes.shouldNotBeNull() shouldBe data
        copied.source.eTag shouldBe copied.stored.eTag
    }

    /** Copying a key that has no object is not found, with S3's NoSuchKey, and makes no copy. */
    @Test
    fun copyingAMissingSourceIsNotFound() = deviceTest {
        // Given: a key under a new prefix, with nothing stored there
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val destination = prefix.key("copy.txt")

        val (error, after) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val error = client.copy(S3Path.fromString(prefix.key("missing.txt")), S3Path.fromString(destination))
                .errorOrFail<AmplifyS3NotFoundException>()

            error to client.getProperties(S3Path.fromString(destination)).errorOrFail<AmplifyS3NotFoundException>()
        }

        // Then: status 404 and the code NoSuchKey, with no text holding a key; getProperties then gets a 404 for the
        // destination, so nothing was copied
        error.statusCode shouldBe 404
        error.s3ErrorCode shouldBe "NoSuchKey"
        listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
            it shouldNotContain prefix.value
        }
        after.statusCode shouldBe 404
    }

    /**
     * A copy into a second bucket goes to that bucket's region and names the source's bucket. It needs a second bucket
     * in clientConfiguration.buckets; V2's backend lists none, so there it skips.
     */
    @Test
    fun copyToASecondBucket() = deviceTest {
        // Given: a second bucket in the configuration's buckets, and an object stored with s3Client.putObject in the
        // default bucket under a new prefix, with a content type and metadata
        val configuration = IntegClients.configuration
        val second = configuration.buckets.entries.sortedBy { it.key }
            .firstOrNull { it.value.bucketName != configuration.bucket }
        assumeTrue("Needs a second bucket in clientConfiguration.buckets (infra/README.md).", second != null)
        val (name, info) = second!!
        val client = IntegClients.client()
        val prefix = TestPrefix.create()
        val key = prefix.key("copied between buckets.txt")
        val data = "copy writes this object to another bucket on the server side.".encodeToByteArray()
        val target = S3Bucket.fromOutputs(name)

        // Each bucket is cleaned up with an SDK client for its own region.
        val (item, copy) = client.s3Client.withConfig { region = info.region }.use { regional ->
            prefix.cleaningUp(client.s3Client, configuration.bucket) {
                prefix.cleaningUp(regional, info.bucketName) {
                    client.s3Client.put(configuration.bucket, key, data, mapOf("color" to "blue"))

                    // When
                    val item = client.copy(
                        S3Path.fromString(key),
                        S3Path.fromString(key),
                        S3CopyOptions { destinationBucket = target }
                    ).valueOrFail()

                    item to client.getProperties(S3Path.fromString(key), S3GetPropertiesOptions { bucket = target })
                        .valueOrFail()
                }
            }
        }

        // Then: the item has the key, and the copy in the second bucket the source's size, content type and metadata,
        // and the item's ETag
        item.path shouldBe key
        copy.size shouldBe data.size.toLong()
        copy.contentType shouldBe "text/plain"
        copy.metadata shouldBe mapOf("color" to "blue")
        copy.eTag shouldBe item.eTag
    }

    // Stores [data] at [key] as "text/plain" with [metadata], as the guest.
    private suspend fun S3Client.put(
        bucket: String,
        key: String,
        data: ByteArray,
        metadata: Map<String, String>
    ): PutObjectResponse = putObject {
        this.bucket = bucket
        this.key = key
        body = ByteStream.fromBytes(data)
        contentType = "text/plain"
        this.metadata = metadata
    }

    // The object's bytes, as the guest.
    private suspend fun S3Client.read(bucket: String, key: String): ByteArray? = getObject(
        GetObjectRequest {
            this.bucket = bucket
            this.key = key
        }
    ) { it.body?.toByteArray() }
}
