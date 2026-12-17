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
package com.amplifyframework.storage.s3.client.internal.transport

import aws.smithy.kotlin.runtime.client.LogMode
import aws.smithy.kotlin.runtime.retries.StandardRetryStrategy
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.MemorySink
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The transfer clients (D41) and where each request goes (D33): one attempt per call and the progress interceptor,
 * copies of the root per region and acceleration, and S3 Transfer Acceleration on data requests only, through a
 * capturing engine.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class TransferClientsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun `a transfer client makes one attempt and counts uploads, while request copies keep the app's retries`() {
        // Given: a client whose configureClient asks for five attempts
        val options = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 5 } } }
        val client = testClient(options = options)
        val clients = client.core.context.clients

        // When
        val transfer = clients.transferClient("us-east-1", accelerate = false)
        val accelerated = clients.transferClient("us-east-1", accelerate = true)
        val elsewhere = clients.transferClient("eu-west-1", accelerate = false)
        val request = clients.client("us-east-1", accelerate = false)

        // Then: each transfer client is its own copy, made once, with one attempt and the interceptor; the request
        // copies keep configureClient's retries and never count (D8)
        transfer shouldNotBeSameInstanceAs request
        clients.transferClient("us-east-1", accelerate = false) shouldBeSameInstanceAs transfer
        listOf(transfer, accelerated, elsewhere).forEach {
            (it.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 1
            it.config.interceptors shouldContain TransferProgressInterceptor
        }
        accelerated.config.enableAccelerate shouldBe true
        elsewhere.config.region shouldBe "eu-west-1"
        (request.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 5
        request.config.interceptors shouldNotContain TransferProgressInterceptor
        (client.s3Client.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 5
    }

    @Test
    fun `a transfer client drops configureClient's timeouts and body logging, which request copies keep`() {
        // Given: a client whose configureClient sets timeouts for the request APIs and logs bodies while debugging
        val options = AmplifyS3ClientOptions {
            configureClient {
                attemptTimeout = 5.seconds
                callTimeout = 15.seconds
                logMode = LogMode.LogRequestWithBody + LogMode.LogResponseWithBody
            }
        }
        val clients = testClient(options = options).core.context.clients

        // When
        val transfer = clients.transferClient("us-east-1", accelerate = false)
        val request = clients.client("eu-west-1", accelerate = false)

        // Then: a part that takes longer than a request's timeout isn't cut, and no body is read whole before OkHttp
        // sends it, which would count it before it went and freeze its progress; headers are still logged
        transfer.config.attemptTimeout shouldBe null
        transfer.config.callTimeout shouldBe null
        transfer.config.logMode shouldBe LogMode.LogRequest + LogMode.LogResponse
        request.config.attemptTimeout shouldBe 5.seconds
        request.config.callTimeout shouldBe 15.seconds
        request.config.logMode shouldBe LogMode.LogRequestWithBody + LogMode.LogResponseWithBody
    }

    @Test
    fun `only data requests go through S3 Transfer Acceleration, whatever the target says`() =
        runTest(timeout = 60.seconds) {
            // Given: a target that asks for acceleration, and an engine that answers every request with an empty 200
            val engine = CapturingHttpEngine()
            val transport = testClient(engine = engine).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), "photos/a.jpg", accelerate = true)
            val file = File.createTempFile("accelerated", ".bin").apply {
                deleteOnExit()
                writeBytes(ByteArray(10))
            }
            val body = UploadBody.FileRegion(file, 0, 9)
            val counter = RecordingCounter(null).counter
            val parts = listOf(CompletedPart(1, "\"a\""))
            val calls: List<suspend () -> Unit> = listOf(
                { transport.putObject(PutRequest(target, null, emptyMap(), null, 10), body, counter) },
                { transport.uploadPart(PartRequest(target, "u", 1, 10), body, counter) },
                { transport.getObject(GetRequest(target, null, null), MemorySink(), counter) },
                { transport.createMultipartUpload(CreateRequest(target, null, emptyMap(), null)) },
                { transport.completeMultipartUpload(CompleteRequest(target, "u", parts)) },
                { transport.abortMultipartUpload(AbortRequest(target, "u")) },
                { transport.listParts(ListPartsRequest(target, "u"), null) },
                { transport.headObject(HeadRequest(target)) }
            )

            // When: each call is made; an empty 200 is a failure for some, which doesn't matter here
            calls.forEach { call -> runCatching { call() } }

            // Then: the three data requests went to the accelerate endpoint, the five control requests to the
            // bucket's regional one (MC 07 BucketResolution.swift:44)
            engine.requests.map { it.host } shouldBe List(3) { "my-app-bucket.s3-accelerate.amazonaws.com" } +
                List(5) { "my-app-bucket.s3.us-east-1.amazonaws.com" }
        }

    @Test
    fun `an accelerated data request for a bucket acceleration can't take fails before anything is sent`() =
        runTest(timeout = 60.seconds) {
            // Given: a dotted bucket, which S3 Transfer Acceleration can't reach, in a target that asks for it
            val engine = CapturingHttpEngine()
            val transport = testClient(engine = engine).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my.dotted.bucket", "us-east-1"), "photos/a.jpg", accelerate = true)

            // When
            val error = shouldThrow<AmplifyS3ConfigurationException> {
                transport.getObject(GetRequest(target, null, null), MemorySink(), RecordingCounter(null).counter)
            }
            transport.abortMultipartUpload(AbortRequest(target, "u"))

            // Then: D33's error, the bucket resolver's own, with nothing sent; a control request for the same target
            // went unaccelerated, path-style
            error.message shouldBe "S3 Transfer Acceleration can't be used with the bucket \"my.dotted.bucket\", " +
                "whose name has a dot or an upper-case letter."
            engine.requests.map { it.host } shouldBe listOf("s3.us-east-1.amazonaws.com")
        }

    @Test
    fun `the process's engine sends each context's transfers through the context's own transport`() {
        // Given: an engine environment built as the process's is, and a client's context
        val environment = EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() })
        val context = testClient().core.context

        // When / Then: the context's SDK transport, and the device's inspector
        environment.transports(context) shouldBeSameInstanceAs context.transport
        context.transport.shouldBeInstanceOf<SdkTransport>()
        environment.inspector.shouldBeInstanceOf<AndroidFileInspector>()
        withClue("a transport per context") {
            testClient().core.context.transport shouldNotBeSameInstanceAs context.transport
        }
    }
}
