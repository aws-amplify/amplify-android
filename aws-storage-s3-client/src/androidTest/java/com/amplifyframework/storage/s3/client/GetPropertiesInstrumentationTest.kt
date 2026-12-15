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
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * getProperties against the test backend's bucket, signed as the guest: what S3 stored, a missing key, an identity path
 * and a key where the guest may not list; another user's private object waits for sign-in. Every object a test stores
 * is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class GetPropertiesInstrumentationTest : S3DeviceTestBase() {
    /** getProperties reads back what s3Client.putObject stored. */
    @Test
    fun getPropertiesReadsWhatPutObjectStored() = deviceTest {
        // Given: an object stored with s3Client.putObject under a new prefix, with a content type and two metadata
        // entries, one named in mixed case
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("properties.txt")
        val data = "getProperties reads this object.".encodeToByteArray()

        val (stored, item) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, data, mapOf("color" to "blue", "Camera-Model" to "X100"))

            // When
            stored to client.getProperties(S3Path.fromString(key)).valueOrFail()
        }

        // Then: the item has the key, the size, the content type, the metadata with its mixed-case name in lowercase,
        // the ETag S3 gave the upload, no version ID, since V2's bucket isn't versioned, and a date within an hour of
        // the device's clock
        item.path shouldBe key
        item.size shouldBe data.size.toLong()
        item.contentType shouldBe "text/plain"
        item.metadata shouldBe mapOf("color" to "blue", "camera-model" to "X100")
        item.eTag.shouldNotBeNull() shouldBe stored.eTag
        stored.versionId.shouldBeNull()
        item.versionId.shouldBeNull()
        val now = Instant.fromEpochMilliseconds(System.currentTimeMillis())
        (now - item.lastModified.shouldNotBeNull()).absoluteValue shouldBeLessThan 1.hours
    }

    /** A key with nothing stored is not found: S3 answers the HEAD with a bodiless 404, the SDK's NotFound. */
    @Test
    fun getPropertiesOfAMissingKeyIsNotFound() = deviceTest {
        // Given: a key under a new prefix, with nothing stored there
        val client = IntegClients.client()
        val key = TestPrefix.create().key("missing.txt")

        // When
        val error = client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()

        // Then: status 404 and the code NotFound, and no text holds the key
        error.statusCode shouldBe 404
        error.s3ErrorCode shouldBe "NotFound"
        error.message shouldBe "The object or its bucket does not exist. S3 returned HTTP 404 NotFound."
        listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach { it shouldNotContain key }
    }

    /** An identity path reads the object at the key its function builds from the guest's identity ID. */
    @Test
    fun getPropertiesResolvesAnIdentityPath() = deviceTest {
        // Given: an object stored at <prefix><identity ID>/identity.txt, under the test's prefix because the guest can
        // reach only public/, and a client with the guest's identity ID provider
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("${IntegClients.identityIdProvider.getIdentityId()}/identity.txt")
        val data = "An identity path reads this object.".encodeToByteArray()

        val (stored, item) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, data)

            // When
            stored to client.getProperties(S3Path.fromIdentityId { prefix.key("$it/identity.txt") }).valueOrFail()
        }

        // Then: the item has that key, with the identity ID in it, and the object's size and ETag
        item.path shouldBe key
        item.size shouldBe data.size.toLong()
        item.eTag shouldBe stored.eTag
    }

    /**
     * A key no one stored, in another identity's private area, is access denied: S3 answers a missing key with a
     * bodiless 403 to credentials that may not list there. This pins that the guest may not list there and how that
     * 403 maps, not that a stored object is refused; that is [anotherUsersPrivateObjectIsAccessDenied]'s case.
     */
    @Test
    fun getPropertiesOfAMissingKeyInAnotherIdentitysPrivateAreaIsAccessDenied() = deviceTest {
        // Given: the guest's client, and a key in the private area of an identity ID that no one has
        val client = IntegClients.client()
        val key = "private/us-east-1:${UUID.randomUUID()}/s3-client-integ/photo.jpg"

        // When
        val error = client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3AccessDeniedException>()

        // Then: status 403 with no code, as a HEAD's refusal has, and no text holds the key
        error.statusCode shouldBe 403
        error.s3ErrorCode.shouldBeNull()
        error.message shouldBe "S3 denied access. S3 returned HTTP 403 with no error code."
        listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach { it shouldNotContain key }
    }

    /**
     * Authorization's refused direction: an object one user stored in their private area is access denied to another
     * user and to the guest. Skips until the harness can sign in, which storing the object needs.
     */
    @Test
    fun anotherUsersPrivateObjectIsAccessDenied() = deviceTest {
        assumeTrue("The harness can't sign in yet, so no user can store a private object (infra/README.md).", false)
    }

    // Stores [data] at [key] as "text/plain", as the guest.
    private suspend fun S3Client.put(
        bucket: String,
        key: String,
        data: ByteArray,
        metadata: Map<String, String> = emptyMap()
    ): PutObjectResponse = putObject {
        this.bucket = bucket
        this.key = key
        body = ByteStream.fromBytes(data)
        contentType = "text/plain"
        this.metadata = metadata
    }
}
