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
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.net.HttpURLConnection
import java.net.URL
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith

/**
 * getUrl against the test backend's bucket, signed as the guest, whose Cognito credentials put a session token in each
 * URL: a GET URL and a PUT URL used by a plain HTTP client, and a URL fetched until it has expired. Every object a test
 * stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class GetUrlInstrumentationTest : S3DeviceTestBase() {
    /** A GET URL downloads the object that s3Client.putObject stored, with HttpURLConnection, which signs nothing. */
    @Test
    fun aGetUrlDownloadsTheObject() = deviceTest {
        // Given: an object stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("download.txt")
        val data = "A presigned GET URL downloads this object.".encodeToByteArray()

        val (result, response) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)

            // When: getUrl presigns a GET URL with the default expiry, and the URL is fetched
            val result = client.getUrl(S3Path.fromString(key)).valueOrFail()
            result to send(result.url)
        }

        // Then: S3 answers 200 with the object's bytes, and expiresAt is about 15 minutes away
        response.status shouldBe 200
        response.body shouldBe data
        val now = Instant.fromEpochMilliseconds(System.currentTimeMillis())
        (result.expiresAt - now - 15.minutes).absoluteValue shouldBeLessThan 1.minutes
    }

    /** A PUT URL uploads an object with HttpURLConnection, in a content type the URL doesn't sign. */
    @Test
    fun aPutUrlUploadsTheObject() = deviceTest {
        // Given: a key under a new prefix with nothing stored
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("upload.txt")
        val data = "A presigned PUT URL uploads this object.".encodeToByteArray()

        val (response, item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When: getUrl presigns a PUT URL, and the bytes are sent to it as text/plain
            val url = client.getUrl(S3Path.fromString(key), S3GetUrlOptions { method = S3AccessMethod.PUT })
                .valueOrFail().url
            val response = send(url, "PUT", data, "text/plain")
            val item = client.getProperties(S3Path.fromString(key)).valueOrFail()
            Triple(response, item, client.s3Client.read(bucket, key))
        }

        // Then: S3 answers 200; getProperties finds the object with the bytes' size and the content type the upload
        // chose, and s3Client reads back the bytes
        response.status shouldBe 200
        item.size shouldBe data.size.toLong()
        item.contentType shouldBe "text/plain"
        stored shouldBe data
    }

    /** A URL valid for 1 second is refused once it has expired: fetched until S3 answers 403, within a bound. */
    @Test
    fun anExpiredUrlIsForbidden() = deviceTest {
        // Given: an object stored under a new prefix, and a GET URL for it that is valid for 1 second
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("expired.txt")

        val refused = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, "This object outlives its URL.".encodeToByteArray())
            val url = client.getUrl(S3Path.fromString(key), S3GetUrlOptions { expires = 1.seconds })
                .valueOrFail().url

            // When: the URL is fetched until S3 refuses it, for at most 30 seconds
            Await.firstOrNull(timeout = 30.seconds) { send(url).takeIf { it.status == 403 } }
                ?: throw AssertionError("S3 still accepted a URL signed for 1 second 30 seconds later.")
        }

        // Then: 403 with AccessDenied and "Request has expired", S3's answer to an expired presigned URL
        val body = refused.body.decodeToString()
        body shouldContain "<Code>AccessDenied</Code>"
        body shouldContain "<Message>Request has expired</Message>"
    }

    /** A response's status and body, an error's included. */
    private class Response(val status: Int, val body: ByteArray)

    // One request with HttpURLConnection, as an app or a browser would make it, sending [body] as [contentType] if set.
    private suspend fun send(
        url: URL,
        method: String = "GET",
        body: ByteArray? = null,
        contentType: String? = null
    ): Response = withContext(Dispatchers.IO) {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = HTTP_TIMEOUT_MILLIS
            connection.readTimeout = HTTP_TIMEOUT_MILLIS
            if (body != null) {
                connection.doOutput = true
                contentType?.let { connection.setRequestProperty("Content-Type", it) }
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            Response(status, stream?.use { it.readBytes() } ?: ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }

    // Stores [data] at [key] as the guest.
    private suspend fun S3Client.put(bucket: String, key: String, data: ByteArray) {
        putObject {
            this.bucket = bucket
            this.key = key
            body = ByteStream.fromBytes(data)
        }
    }

    // The object at [key], read as the guest.
    private suspend fun S3Client.read(bucket: String, key: String): ByteArray? = getObject(
        GetObjectRequest {
            this.bucket = bucket
            this.key = key
        }
    ) { it.body?.toByteArray() }

    private companion object {
        const val HTTP_TIMEOUT_MILLIS = 30_000
    }
}
