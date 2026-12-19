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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * uploadFile's multipart route end to end, and one PutObject where the routes' rules differ, against MockWebServer 5 on
 * 127.0.0.1 (§7): the real coordinator, transport and SDK client with its OkHttp engine, over http:// and path-style,
 * with static credentials; the JVM's file inspector stands in for `Os.stat`. The server answers each of S3's calls by
 * its method and query, so parts that run at once may come in either order. Nothing goes to AWS.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadWireTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    // S3's multipart calls: a Create of mpu-1, each part's 200 with its ETag unless it is [refusedPart], whose 403
    // names the key, the Complete's object, and the abort's 204; and a PutObject's 200. Every request is kept.
    private class MultipartS3(private val refusedPart: Int? = null) : Dispatcher() {
        val requests = CopyOnWriteArrayList<RecordedRequest>()

        /** The first abort, once it came. */
        val abort = CompletableDeferred<RecordedRequest>()

        // The SDK expects 100 Continue before a body of 2 MiB or more; OkHttp ignores one it didn't ask for.
        override fun peek(): MockResponse = MockResponse.Builder().add100Continue().build()

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request
            val url = request.url
            return when {
                request.method == "POST" && "uploads" in url.queryParameterNames -> xml(
                    "InitiateMultipartUploadResult",
                    "<Bucket>my-app-bucket</Bucket><Key>$KEY</Key><UploadId>mpu-1</UploadId>"
                )
                request.method == "PUT" -> when (val part = url.queryParameter("partNumber")?.toInt()) {
                    null -> ok("ETag" to "\"put\"")
                    refusedPart -> refused()
                    else -> ok("ETag" to "\"etag-$part\"")
                }
                request.method == "POST" -> xml(
                    "CompleteMultipartUploadResult",
                    "<Bucket>my-app-bucket</Bucket><Key>$KEY</Key><ETag>\"etag-mpu\"</ETag>",
                    "x-amz-version-id" to "v1"
                )
                request.method == "DELETE" -> MockResponse.Builder().code(204).build().also { abort.complete(request) }
                else -> MockResponse.Builder().code(400).build()
            }
        }

        fun of(method: String): List<RecordedRequest> = requests.filter { it.method == method }

        private fun ok(vararg headers: Pair<String, String>) = MockResponse.Builder().code(200).apply {
            headers.forEach { (name, value) -> setHeader(name, value) }
        }.build()

        private fun xml(element: String, content: String, vararg headers: Pair<String, String>) =
            MockResponse.Builder().code(200).setHeader("Content-Type", "application/xml").apply {
                headers.forEach { (name, value) -> setHeader(name, value) }
            }.body(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                    "<$element xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">$content</$element>"
            ).build()

        private fun refused() = MockResponse.Builder().code(403).setHeader("Content-Type", "application/xml").body(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>AccessDenied</Code><Message>Not authorized on " +
                "arn:aws:s3:::my-app-bucket/$KEY</Message></Error>"
        ).build()
    }

    // A client whose threshold is 100 bytes and whose requests go to [s3]'s server, on an engine of its own with real
    // dispatchers and an in-memory store; [block] gets it, then the client's SDK clients, the server and the engine are
    // closed.
    private suspend fun withClient(s3: MultipartS3, block: suspend (AmplifyS3Client) -> Unit) {
        val server: MockWebServer = loopbackServer().apply { dispatcher = s3 }
        val runtime = TransferRuntime(
            EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() }, inspector = JvmFileInspector)
        )
        val client = AmplifyS3Client(
            ApplicationProvider.getApplicationContext(),
            testCredentials,
            testConfiguration,
            AmplifyS3ClientOptions {
                multipartUploadThreshold = 100
                configureClient {
                    endpointUrl = Url.parse("http://127.0.0.1:${server.port}")
                    forcePathStyle = true
                }
            },
            ClientDependencies(runtime = runtime, logger = RecordingLogger())
        )
        try {
            block(client)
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

    @Test
    fun `a file over the threshold goes up as a Create, its parts in place and a Complete naming them in order`() =
        runTest(timeout = 60.seconds) {
            // Given: a file of 5 MiB and a byte, and a client whose threshold is 100 bytes
            val s3 = MultipartS3()
            val local = randomFile(5 * MIB + 1)
            val options = S3UploadFileOptions {
                contentType = "video/mp4"
                metadata = mapOf("camera" to "X100", "caption" to "Café")
                serverSideEncryption = S3ServerSideEncryption.awsKms("alias/uploads")
            }

            withClient(s3) { client ->
                // When
                val result = client.uploadFile(S3Path.fromString(KEY), local, options).result()

                // Then: the Create is a POST of the key with uploads, the content type, the ASCII value as it is, the
                // other as an RFC 2047 word, and SSE-KMS with its key (D16, D17)
                val create = s3.of("POST").first()
                create.url.encodedPath shouldBe "/my-app-bucket/$KEY"
                create.headers["Content-Type"] shouldBe "video/mp4"
                create.headers["x-amz-meta-camera"] shouldBe "X100"
                create.headers["x-amz-meta-caption"] shouldBe "=?UTF-8?B?Q2Fmw6k=?="
                create.headers["x-amz-server-side-encryption"] shouldBe "aws:kms"
                create.headers["x-amz-server-side-encryption-aws-kms-key-id"] shouldBe "alias/uploads"

                // And: two PUTs of upload mpu-1, part 1 the file's first 5 MiB and part 2 its last byte, with none of
                // the object's headers
                val parts = s3.of("PUT").sortedBy { it.url.queryParameter("partNumber")!!.toInt() }
                parts.map { it.url.queryParameter("partNumber") } shouldBe listOf("1", "2")
                parts.forEach { part ->
                    part.url.queryParameter("uploadId") shouldBe "mpu-1"
                    part.headers.names().filter { it.lowercase().startsWith("x-amz-meta-") }.shouldBeEmpty()
                    part.headers["x-amz-server-side-encryption"].shouldBeNull()
                }
                val bytes = local.readBytes()
                parts[0].payload().contentEquals(bytes.copyOfRange(0, (5 * MIB).toInt())) shouldBe true
                parts[1].payload().contentEquals(bytes.copyOfRange((5 * MIB).toInt(), bytes.size)) shouldBe true

                // And: the Complete is a POST with the upload ID, naming parts 1 and 2 in order with their ETags; the
                // value has the Complete's ETag and version ID
                val complete = s3.of("POST").last()
                complete.url.queryParameter("uploadId") shouldBe "mpu-1"
                val body = complete.body?.utf8().orEmpty()
                Regex("<PartNumber>(\\d+)</PartNumber>").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                    listOf("1", "2")
                Regex("<ETag>([^<]*)</ETag>").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                    listOf("\"etag-1\"", "\"etag-2\"")
                result.shouldBeSuccess().data.item.run {
                    eTag shouldBe "\"etag-mpu\""
                    versionId shouldBe "v1"
                    size shouldBe 5 * MIB + 1
                }
                s3.of("DELETE").shouldBeEmpty()
            }
        }

    @Test
    fun `a part S3 refuses fails the upload with its error, naming no key, and the upload is aborted`() =
        runTest(timeout = 60.seconds) {
            // Given: S3 refuses part 2 with 403 AccessDenied, whose message names the object's ARN
            val s3 = MultipartS3(refusedPart = 2)

            withClient(s3) { client ->
                // When
                val result = client.uploadFile(S3Path.fromString(KEY), randomFile(5 * MIB + 1)).result()

                // Then: access denied, with S3's status and code, no text naming the key; one DELETE aborts mpu-1
                val error = result.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
                error.statusCode shouldBe 403
                error.s3ErrorCode shouldBe "AccessDenied"
                listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
                    it shouldNotContain KEY
                }
                // The result doesn't wait for the abort, which follows the stopped parts (T6): a bound in real time.
                withContext(Dispatchers.Default) { withTimeout(10.seconds) { s3.abort.await() } }
                    .url.queryParameter("uploadId") shouldBe "mpu-1"
                s3.of("DELETE").size shouldBe 1
                s3.of("POST").size shouldBe 1
            }
        }

    @Test
    fun `one PutObject sends the first in sorted order of names equal but for case, and a multipart upload nothing`() =
        runTest(timeout = 60.seconds) {
            // Given: Swift's metadata of c7588e4c4, two names a header can't tell apart, and a client whose threshold
            // is 100 bytes
            val s3 = MultipartS3()
            val given = mapOf("camera" to "Z9", "Camera" to "X100")
            val options = S3UploadFileOptions { metadata = given }

            withClient(s3) { client ->
                // When: a file of 101 bytes is uploaded, then one of the threshold's 100
                val multipart = client.uploadFile(S3Path.fromString(KEY), randomFile(101), options).result()
                val single = client.uploadFile(S3Path.fromString(KEY), randomFile(100), options).result()

                // Then: the multipart upload fails with validation before any request, as Swift's does
                multipart.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                    "Two metadata names differ only in case, and a multipart upload sends its metadata as headers, " +
                    "whose names ignore case, so it would send only one of them."

                // And: the one PutObject keeps PR 19's rule, one header carrying the value of the name first in sorted
                // order, and its item keeps both names, as Swift's items do
                val put = s3.requests.single()
                put.method shouldBe "PUT"
                put.url.queryParameter("partNumber").shouldBeNull()
                put.headers.values("x-amz-meta-camera") shouldBe listOf("X100")
                single.shouldBeSuccess().data.item.metadata shouldBe given
            }
        }

    private companion object {
        const val KEY = "public/video.mp4"
        const val MIB = 1_024L * 1_024
    }
}
