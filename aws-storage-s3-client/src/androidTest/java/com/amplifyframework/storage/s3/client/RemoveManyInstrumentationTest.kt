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
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.operationName
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.Test
import org.junit.runner.RunWith

/**
 * removeMany against the test backend's bucket, signed as the guest. S3 may report a batch's keys in another order than
 * they were sent, so the tests compare keys as sets. Every object a test stores, and every key it removes but one the
 * guest may not remove, is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class RemoveManyInstrumentationTest : S3DeviceTestBase() {
    /**
     * 1,001 keys go in two DeleteObjects, 1,000 and then 1, which S3 accepts with the SDK's CRC32 checksum, and S3
     * reports every key removed, though no object has one.
     */
    @Test
    fun removeManySends1001KeysInTwoRequests() = deviceTest {
        // Given: 1,001 keys under a new prefix with nothing stored, and a client whose DeleteObjects attempts are
        // recorded as they are sent
        val recorder = DeleteObjectsRecorder()
        val client = IntegClients.client { configureClient { interceptors += recorder } }
        val prefix = TestPrefix.create()
        val keys = List(1_001) { prefix.key("missing-$it.txt") }

        // When
        val result = client.removeMany(keys.map { S3Path.fromString(it) }).valueOrFail()

        // Then: every key comes back removed, with no failures and nothing unsent; the first attempts carried 1,000
        // keys and then 1, each with an x-amz-checksum-crc32, which S3 accepted; in a bucket without versioning nothing
        // was created, so there is nothing to clean up
        result.removedItems.map { it.path } shouldContainExactlyInAnyOrder keys
        result.failures.shouldBeEmpty()
        result.unsentPaths.shouldBeEmpty()
        val firstAttempts = recorder.attempts.filter { it.attempt.orEmpty().startsWith("attempt=1;") }
        firstAttempts.map { it.keyCount } shouldBe listOf(1_000, 1)
        firstAttempts.forEach { it.checksum.shouldNotBeNull().shouldNotBeEmpty() }
    }

    /** removeMany removes an object that s3Client.putObject stored, so getProperties no longer finds it. */
    @Test
    fun removeManyRemovesAStoredObject() = deviceTest {
        // Given: an object stored with s3Client.putObject under a new prefix, which getProperties finds, and a key
        // under that prefix with no object
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val stored = prefix.key("stored.txt")
        val missing = prefix.key("missing.txt")

        val (result, after) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, stored)
            client.getProperties(S3Path.fromString(stored)).valueOrFail().path shouldBe stored

            // When
            val result = client.removeMany(listOf(S3Path.fromString(stored), S3Path.fromString(missing))).valueOrFail()

            result to client.getProperties(S3Path.fromString(stored)).errorOrFail<AmplifyS3NotFoundException>()
        }

        // Then: both keys come back removed, with no failures and nothing unsent; getProperties then gets a 404 with
        // the SDK's NotFound code
        result.removedItems.map { it.path } shouldContainExactlyInAnyOrder listOf(stored, missing)
        result.failures.shouldBeEmpty()
        result.unsentPaths.shouldBeEmpty()
        after.statusCode shouldBe 404
        after.s3ErrorCode shouldBe "NotFound"
    }

    /**
     * A key with the characters XML escapes, quotes and a non-ASCII letter reaches S3 as it was given: S3 removes that
     * object and reports its key unchanged.
     */
    @Test
    fun aKeyWithCharactersXmlEscapesIsRemoved() = deviceTest {
        // Given: an object stored with s3Client.putObject, whose key has a space, "<", ">", "&", both quotes and U+00E9
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("a <b> & \"c\" 'd' \u00E9.txt")

        val (result, after) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key)

            // When
            val result = client.removeMany(listOf(S3Path.fromString(key))).valueOrFail()

            result to client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()
        }

        // Then: the key comes back removed exactly, and getProperties then gets a 404
        result.removedItems.map { it.path } shouldBe listOf(key)
        result.failures.shouldBeEmpty()
        after.statusCode shouldBe 404
    }

    /** A key the guest may not remove comes back in failures with S3's AccessDenied, and the call removes the rest. */
    @Test
    fun aKeyTheGuestMayNotRemoveIsAFailure() = deviceTest {
        // Given: a random key under protected/, where guests may read but neither write nor remove, so nothing can be
        // stored there, as infra/README.md requires of a key outside a TestPrefix; and a key under a new prefix in the
        // guest's public/ area; neither has an object
        val client = IntegClients.client()
        val denied = "protected/s3-client-integ/${UUID.randomUUID()}/denied.txt"
        val allowed = TestPrefix.create().key("allowed.txt")

        // When
        val result = client.removeMany(listOf(S3Path.fromString(denied), S3Path.fromString(allowed))).valueOrFail()

        // Then: S3 refused the protected key alone, as a per-key error in a 200 rather than a 403 for the request:
        // failures has it with the code AccessDenied and S3's message, and removedItems has the public key
        result.failures.map { it.path to it.code } shouldBe listOf(denied to "AccessDenied")
        result.failures.single().message.shouldNotBeNull().shouldNotBeEmpty()
        result.removedItems.map { it.path } shouldBe listOf(allowed)
        result.unsentPaths.shouldBeEmpty()
    }

    /**
     * Keys with a carriage return, alone and before a line feed, are removed and reported as they were sent: the SDK
     * escapes the CR, which S3's parser would otherwise read as a line feed. The keys differ only in that line end, so
     * they share a form and only an echo that keeps each CR, as the SDK reads it, reports them as sent.
     */
    @Test
    fun crAndCrlfKeysAreReportedAsSent() = deviceTest {
        // Given: objects stored with s3Client.putObject at a key with a CR and at one with a CRLF in its place, which
        // the cleanup deletes alone, with DeleteObject, so it doesn't rest on how XML carries them
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val keys = listOf(prefix.key("line\rend.txt"), prefix.key("line\r\nend.txt"))

        val (result, after) = prefix.cleaningUp(client.s3Client, bucket, deleteAlone = keys) {
            keys.forEach { client.s3Client.put(bucket, it) }

            // When
            val result = client.removeMany(keys.map { S3Path.fromString(it) }).valueOrFail()

            result to keys.map { client.getProperties(S3Path.fromString(it)).errorOrFail<AmplifyS3NotFoundException>() }
        }

        // Then: both come back removed with their keys exactly, CRs included, so S3's echoes kept each CR; and
        // getProperties then gets a 404 for each, so S3 removed those objects rather than a key with an LF in their
        // place
        result.removedItems.map { it.path } shouldContainExactlyInAnyOrder keys
        result.failures.shouldBeEmpty()
        after.map { it.statusCode } shouldBe listOf(404, 404)
    }

    // Stores a short text object at [key] as "text/plain", as the guest.
    private suspend fun S3Client.put(bucket: String, key: String) {
        putObject {
            this.bucket = bucket
            this.key = key
            body = ByteStream.fromString("removeMany deletes this object.")
            contentType = "text/plain"
        }
    }
}

/**
 * Records each DeleteObjects attempt as it is sent, through `configureClient { interceptors += recorder }`: its
 * `amz-sdk-request` header, how many keys its body has, and its `x-amz-checksum-crc32`.
 */
private class DeleteObjectsRecorder : HttpInterceptor {
    /** One attempt; [attempt] is the header, such as "attempt=1; max=3", which an SDK retry counts up. */
    data class Attempt(val attempt: String?, val keyCount: Int, val checksum: String?)

    private val lock = ReentrantLock()
    private val recorded = mutableListOf<Attempt>()

    /** Every DeleteObjects attempt, oldest first. */
    val attempts: List<Attempt>
        get() = lock.withLock { recorded.toList() }

    override fun readBeforeTransmit(context: ProtocolRequestInterceptorContext<Any, HttpRequest>) {
        if (context.executionContext.operationName != "DeleteObjects") return
        val request = context.protocolRequest
        // The SDK holds a DeleteObjects body in memory; each key is one Key element, since a key's "<" is escaped.
        val body = (request.body as? HttpBody.Bytes)?.bytes()?.decodeToString().orEmpty()
        val attempt = Attempt(
            attempt = request.headers["amz-sdk-request"],
            keyCount = body.split("<Key>").size - 1,
            checksum = request.headers["x-amz-checksum-crc32"]
        )
        lock.withLock { recorded += attempt }
    }
}
