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
 * list against the test backend's bucket, signed as the guest: a page size of 1 walking the top level, Include listing
 * every object, and keys whose url-encoded form the client must decode exactly once. Every object a test stores is
 * under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class ListInstrumentationTest : S3DeviceTestBase() {
    /** With Exclude and a page size of 1, each page holds one top-level entry, since S3 counts a prefix as one. */
    @Test
    fun aPageSizeOfOneWalksTheTopLevel() = deviceTest {
        // Given: "1.txt", "2.txt" and "3.txt" under a new prefix, and "sub/4.txt" under its "sub/" prefix, each stored
        // with s3Client.putObject
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()

        val (stored, pages) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.store(bucket, prefix, "1.txt", "2.txt", "3.txt", "sub/4.txt")

            // When: list walks the prefix with Exclude and a page size of 1, passing each page's nextToken to the next
            // call until a page has none, at most 10 pages
            val pages = mutableListOf<S3ListResult>()
            var token: String? = null
            do {
                val options = S3ListOptions {
                    subpathStrategy = S3SubpathStrategy.Exclude()
                    pageSize = 1
                    nextToken = token
                }
                val page = client.list(S3Path.fromString(prefix.value), options).valueOrFail()
                pages += page
                token = page.nextToken
            } while (token != null && pages.size < 10)
            stored to pages
        }

        // Then: four pages, the three objects in turn, each as stored, then no object and the "sub/" prefix in full;
        // every page but the last has a next token
        val none = emptyList<String>()
        pages.map { page -> page.items.map { it.path } } shouldBe
            listOf(listOf(prefix.key("1.txt")), listOf(prefix.key("2.txt")), listOf(prefix.key("3.txt")), none)
        pages.map { it.excludedSubpaths } shouldBe listOf(none, none, none, listOf(prefix.key("sub/")))
        pages.map { it.hasNextPage } shouldBe listOf(true, true, true, false)
        pages.flatMap { it.items }.forEach { it.shouldBeStored(stored) }
    }

    /** With the default options, one page holds every object under the prefix, nested ones too, in key order. */
    @Test
    fun includeListsEveryObject() = deviceTest {
        // Given: the same four objects under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()

        val (stored, page) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.store(bucket, prefix, "1.txt", "2.txt", "3.txt", "sub/4.txt")

            // When
            stored to client.list(S3Path.fromString(prefix.value)).valueOrFail()
        }

        // Then: all four, "sub/4.txt" included, each as stored, with no content type, metadata or version ID; no
        // excluded subpaths and no next token
        page.items.map { it.path } shouldBe listOf("1.txt", "2.txt", "3.txt", "sub/4.txt").map(prefix::key)
        page.items.forEach { item ->
            item.shouldBeStored(stored)
            item.contentType.shouldBeNull()
            item.metadata shouldBe emptyMap()
            item.versionId.shouldBeNull()
        }
        page.excludedSubpaths.shouldBeEmpty()
        page.nextToken.shouldBeNull()
        page.hasNextPage shouldBe false
    }

    /**
     * A key with a space, a plus and a literal "%41" comes back exactly: S3 sends it url-encoded, and the client
     * decodes it once, so the space isn't a plus, the plus isn't a space and "%41" isn't "A"; the listed key then reads
     * the object.
     */
    @Test
    fun aKeyWithASpaceAndAPlusRoundTrips() = deviceTest {
        // Given: an object stored with s3Client.putObject at a key with a space, a plus and "%41"
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("a b+c%41.txt")

        val (stored, listed) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.store(bucket, prefix, "a b+c%41.txt")

            // When: the prefix is listed, and the listed key's properties are read
            val page = client.list(S3Path.fromString(prefix.value)).valueOrFail()
            val properties = page.items.map { client.getProperties(S3Path.fromString(it.path)).valueOrFail() }
            stored to (page to properties)
        }

        // Then: the one item has the key exactly, not "a b c%41.txt", "a+b+c%41.txt" or "a b+cA.txt", and reading it
        // finds the object stored
        val (page, properties) = listed
        page.items.map { it.path } shouldBe listOf(key)
        page.items.single().shouldBeStored(stored)
        properties.map { it.path to it.eTag } shouldBe listOf(key to stored.getValue(key).eTag)
    }

    /**
     * A key with U+0001, which XML 1.0 can't carry, is listed: S3 sends it as "%01" because the client asks for the url
     * encoding, and the client decodes it; the SDK would read its unencoded form too. The listed key then reads the
     * object.
     */
    @Test
    fun aKeyXml10CannotCarryIsListable() = deviceTest {
        // Given: an object stored with s3Client.putObject at a key with U+0001, which a PutObject carries in its path
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val name = "ctrl\u0001.txt"
        val key = prefix.key(name)

        // A DeleteObjects body can't carry the key, so the cleanup deletes it alone, with a DeleteObject.
        val (stored, listed) = prefix.cleaningUp(client.s3Client, bucket, deleteAlone = listOf(key)) {
            val stored = client.s3Client.store(bucket, prefix, name)

            // When: the prefix is listed, and the listed key's properties are read
            val page = client.list(S3Path.fromString(prefix.value)).valueOrFail()
            val properties = page.items.map { client.getProperties(S3Path.fromString(it.path)).valueOrFail() }
            stored to (page to properties)
        }

        // Then: the one item has the key exactly, U+0001 included, and reading it finds the object stored
        val (page, properties) = listed
        page.items.map { it.path } shouldBe listOf(key)
        page.items.single().shouldBeStored(stored)
        properties.map { it.path to it.eTag } shouldBe listOf(key to stored.getValue(key).eTag)
    }

    // What S3 stored for one key.
    private data class Stored(val size: Long, val eTag: String?)

    // Stores each of [names] under [prefix] as "text/plain", and returns what S3 stored, by key.
    private suspend fun S3Client.store(bucket: String, prefix: TestPrefix, vararg names: String): Map<String, Stored> =
        names.associate { name ->
            val data = "list reads $name".encodeToByteArray()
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
