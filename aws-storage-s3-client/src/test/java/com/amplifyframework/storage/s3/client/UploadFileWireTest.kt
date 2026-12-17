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

import androidx.test.core.app.ApplicationProvider
import aws.smithy.kotlin.runtime.net.url.Url
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.loopbackServer
import com.amplifyframework.storage.s3.client.support.payload
import com.amplifyframework.storage.s3.client.support.randomFile
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testCredentials
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * uploadFile end to end against MockWebServer 5 on 127.0.0.1 (§7): the real coordinator, transport and SDK client
 * with its OkHttp engine, over http:// and path-style, with static credentials; the JVM's file inspector stands in for
 * `Os.stat`. Nothing goes to AWS.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class UploadFileWireTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    // A client whose requests go to [server], on an engine of its own with real dispatchers and an in-memory store;
    // [block] gets it, then the client's SDK clients, the server and the engine are closed.
    private suspend fun withClient(block: suspend (AmplifyS3Client, MockWebServer) -> Unit) {
        val server = loopbackServer()
        val runtime = TransferRuntime(
            EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() }, inspector = JvmFileInspector)
        )
        val client = AmplifyS3Client(
            ApplicationProvider.getApplicationContext(),
            testCredentials,
            testConfiguration,
            AmplifyS3ClientOptions {
                configureClient {
                    endpointUrl = Url.parse("http://127.0.0.1:${server.port}")
                    forcePathStyle = true
                }
            },
            ClientDependencies(runtime = runtime, logger = RecordingLogger())
        )
        try {
            block(client, server)
        } finally {
            runtime.shutdownForTests()
            val clients = client.core.context.clients
            // The transfer clients first, as WireClient closes them: a test that sent nothing makes them here.
            clients.dataClient(testConfiguration.region, accelerate = false).close()
            clients.controlClient(testConfiguration.region).close()
            clients.client(testConfiguration.region, accelerate = false).close()
            client.s3Client.close()
            server.close()
        }
    }

    private fun MockWebServer.request(): RecordedRequest =
        checkNotNull(takeRequest(5, TimeUnit.SECONDS)) { "No request came." }

    private fun ok(vararg headers: Pair<String, String>): MockResponse = MockResponse.Builder().code(200).apply {
        headers.forEach { (name, value) -> setHeader(name, value) }
    }.build()

    @Test
    fun `uploadFile sends one PutObject with its content type, metadata and SSE, and returns S3's ETag and version`() =
        runTest(timeout = 60.seconds) {
            withClient { client, server ->
                // Given: a 256 KiB file, and S3's 200 with an ETag and a version ID
                val local = randomFile(256 * 1024L)
                server.enqueue(ok("ETag" to "\"put\"", "x-amz-version-id" to "v1"))
                val options = S3UploadFileOptions {
                    contentType = "image/jpeg"
                    metadata = mapOf("camera" to "X100", "caption" to "Café")
                    serverSideEncryption = S3ServerSideEncryption.awsKms("alias/uploads")
                }

                // When
                val result = client.uploadFile(S3Path.fromString("public/photo.jpg"), local, options).result()

                // Then: one PUT of the whole file to the key, path-style, with the content type, the ASCII value as it
                // is, the other as an RFC 2047 encoded word of its UTF-8, and SSE-KMS with its key (D16, D17)
                val request = server.request()
                request.method shouldBe "PUT"
                request.url.encodedPath shouldBe "/my-app-bucket/public/photo.jpg"
                request.headers["Content-Type"] shouldBe "image/jpeg"
                request.headers["x-amz-meta-camera"] shouldBe "X100"
                request.headers["x-amz-meta-caption"] shouldBe "=?UTF-8?B?Q2Fmw6k=?="
                request.headers["x-amz-server-side-encryption"] shouldBe "aws:kms"
                request.headers["x-amz-server-side-encryption-aws-kms-key-id"] shouldBe "alias/uploads"
                request.payload().contentEquals(local.readBytes()) shouldBe true

                // And: the value is the object, its ETag and version ID S3's, its content type and metadata as given
                result.shouldBeSuccess().data.item shouldBe S3Item(
                    path = "public/photo.jpg",
                    size = 256 * 1024L,
                    eTag = "\"put\"",
                    contentType = "image/jpeg",
                    metadata = mapOf("camera" to "X100", "caption" to "Café"),
                    versionId = "v1"
                )
                server.requestCount shouldBe 1
            }
        }

    @Test
    fun `uploadFile sends its metadata by PR 19's rules, and its value keeps the metadata as given`() =
        runTest(timeout = 60.seconds) {
            withClient { client, server ->
                // Given: metadata with two names a header can't tell apart, a value with a space at either end and a
                // value that holds an RFC 2047 encoded word of its own, and S3's 200 (PR 19's Swift parity)
                server.enqueue(ok("ETag" to "\"put\""))
                val given = linkedMapOf(
                    "author" to "Bo",
                    "Author" to "Ana",
                    "draft" to " Draft ",
                    "word" to "=?UTF-8?B?Q2Fmw6k=?="
                )

                // When
                val result = client.uploadFile(
                    S3Path.fromString("public/photo.jpg"),
                    randomFile(10),
                    S3UploadFileOptions { metadata = given }
                ).result()

                // Then: no name is refused, and one header carries the value of the name first in sorted order; the
                // padded value went as given, which OkHttp trimmed, and the encoded word as given, for S3 to decode
                val request = server.request()
                request.headers.values("x-amz-meta-author") shouldBe listOf("Ana")
                request.headers["x-amz-meta-draft"] shouldBe "Draft"
                request.headers["x-amz-meta-word"] shouldBe "=?UTF-8?B?Q2Fmw6k=?="

                // And: the value keeps the metadata as given, both names and the spaces included, as Swift's items do
                result.shouldBeSuccess().data.item.metadata shouldBe given
                server.requestCount shouldBe 1
            }
        }

    @Test
    fun `an SSE-S3 upload sends AES256 with no key, and one without SSE sends neither, as octet-stream`() =
        runTest(timeout = 60.seconds) {
            withClient { client, server ->
                // Given: two small files, and two 200s, the second without an ETag
                server.enqueue(ok("ETag" to "\"sse\""))
                server.enqueue(ok())

                // When
                val sse = client.uploadFile(
                    S3Path.fromString("public/sse.bin"),
                    randomFile(10),
                    S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.AES256 }
                ).result()
                val plain = client.uploadFile(S3Path.fromString("public/plain.bin"), randomFile(10)).result()

                // Then: one PutObject each, never multipart; SSE-S3 names AES256 alone; the other sends no SSE and
                // the default content type, and S3's 200 without an ETag is still the object, with none
                val first = server.request()
                first.method shouldBe "PUT"
                first.headers["x-amz-server-side-encryption"] shouldBe "AES256"
                first.headers["x-amz-server-side-encryption-aws-kms-key-id"].shouldBeNull()
                sse.shouldBeSuccess().data.item.eTag shouldBe "\"sse\""
                val second = server.request()
                second.headers["x-amz-server-side-encryption"].shouldBeNull()
                second.headers["Content-Type"] shouldBe "application/octet-stream"
                plain.shouldBeSuccess().data.item.run {
                    eTag.shouldBeNull()
                    contentType shouldBe "application/octet-stream"
                }
                server.requestCount shouldBe 2
            }
        }

    @Test
    fun `S3's AccessDenied fails the upload after one request, its text naming no key`() =
        runTest(timeout = 60.seconds) {
            withClient { client, server ->
                // Given: S3's 403, whose message names the object's ARN
                val key = "private/us-east-1:abcd/photo.jpg"
                server.enqueue(
                    MockResponse.Builder().code(403).setHeader("Content-Type", "application/xml").body(
                        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>AccessDenied</Code><Message>Not " +
                            "authorized on arn:aws:s3:::my-app-bucket/$key</Message></Error>"
                    ).build()
                )

                // When
                val result = client.uploadFile(S3Path.fromString(key), randomFile(10)).result()

                // Then: access denied, with S3's status and code, after one PutObject, neither the SDK nor the policy
                // retrying it; no text holds the key
                val error = result.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
                error.statusCode shouldBe 403
                error.s3ErrorCode shouldBe "AccessDenied"
                listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
                    it shouldNotContain key
                }
                server.request().method shouldBe "PUT"
                server.requestCount shouldBe 1
            }
        }
}
