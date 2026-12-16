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
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.junit.Test
import org.junit.runner.RunWith

/**
 * listAll against the test backend's bucket, signed as the guest: Include listing every object under a prefix, and
 * Exclude its top level. S3 pages at 1,000 entries, more objects than a test should store, so each listing here is one
 * page; ListAllTest covers listings of several pages. Every object a test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class ListAllInstrumentationTest : S3DeviceTestBase() {
    /** With the default options, every object under the prefix, nested ones too, in key order. */
    @Test
    fun includeListsEveryObject() = deviceTest {
        // Given: "1.txt", "2.txt" and "3.txt" under a new prefix, and "sub/4.txt" under its "sub/" prefix, each stored
        // with s3Client.putObject
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()

        val (stored, result) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.store(bucket, prefix, "1.txt", "2.txt", "3.txt", "sub/4.txt")

            // When
            stored to client.listAll(S3Path.fromString(prefix.value)).valueOrFail()
        }

        // Then: all four, "sub/4.txt" included, each as stored, with no content type, metadata or version ID, and no
        // excluded subpaths
        result.items.map { it.path } shouldBe listOf("1.txt", "2.txt", "3.txt", "sub/4.txt").map(prefix::key)
        result.items.forEach { item ->
            item.shouldBeStored(stored)
            item.contentType.shouldBeNull()
            item.metadata shouldBe emptyMap()
            item.versionId.shouldBeNull()
        }
        result.excludedSubpaths.shouldBeEmpty()
    }

    /** With Exclude, the objects directly under the prefix, and the nested prefix, in full, as an excluded subpath. */
    @Test
    fun excludeListsTheTopLevel() = deviceTest {
        // Given: the same four objects under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()

        val (stored, result) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.store(bucket, prefix, "1.txt", "2.txt", "3.txt", "sub/4.txt")

            // When
            val options = S3ListAllOptions { subpathStrategy = S3SubpathStrategy.Exclude() }
            stored to client.listAll(S3Path.fromString(prefix.value), options).valueOrFail()
        }

        // Then: "1.txt", "2.txt" and "3.txt" in key order, each as stored, and "<prefix>sub/" as the one excluded
        // subpath
        result.items.map { it.path } shouldBe listOf("1.txt", "2.txt", "3.txt").map(prefix::key)
        result.items.forEach { it.shouldBeStored(stored) }
        result.excludedSubpaths shouldBe listOf(prefix.key("sub/"))
    }

    // What S3 stored for one key.
    private data class Stored(val size: Long, val eTag: String?)

    // Stores each of [names] under [prefix] as "text/plain", and returns what S3 stored, by key.
    private suspend fun S3Client.store(bucket: String, prefix: TestPrefix, vararg names: String): Map<String, Stored> =
        names.associate { name ->
            val data = "listAll reads $name".encodeToByteArray()
            val response = putObject {
                this.bucket = bucket
                key = prefix.key(name)
                body = ByteStream.fromBytes(data)
                contentType = "text/plain"
            }
            prefix.key(name) to Stored(data.size.toLong(), response.eTag)
        }

    // This item is one [stored] object, with its size and ETag, and was modified within an hour of the device's clock.
    private fun S3Item.shouldBeStored(stored: Map<String, Stored>) = withClue(path) {
        val expected = stored[path].shouldNotBeNull()
        size shouldBe expected.size
        eTag.shouldNotBeNull() shouldBe expected.eTag
        val now = Instant.fromEpochMilliseconds(System.currentTimeMillis())
        (now - lastModified.shouldNotBeNull()).absoluteValue shouldBeLessThan 1.hours
    }
}
