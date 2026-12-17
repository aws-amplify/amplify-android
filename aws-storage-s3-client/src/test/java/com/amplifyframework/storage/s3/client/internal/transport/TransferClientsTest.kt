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
import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import aws.smithy.kotlin.runtime.client.logMode
import aws.smithy.kotlin.runtime.client.operationName
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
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
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The transfer clients (D41) and where each request goes (D33): one attempt per call and no timeout; data clients that
 * count uploads and log nothing, and control clients that log as `configureClient` says, as Swift's URLSession and SDK
 * calls do; copies of the root per region and acceleration, and S3 Transfer Acceleration on data requests only,
 * through a capturing engine.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class TransferClientsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val appLogMode = LogMode.LogRequestWithBody + LogMode.LogResponseWithBody

    // A configureClient that sets timeouts for the request APIs and logs bodies while debugging.
    private fun timedAndLogged() = AmplifyS3ClientOptions {
        configureClient {
            attemptTimeout = 5.seconds
            callTimeout = 15.seconds
            logMode = appLogMode
        }
    }

    // Records each call's operation and the log mode it runs with, which its client set; every copy keeps it.
    private class LogModes : HttpInterceptor {
        val seen = CopyOnWriteArrayList<Pair<String?, LogMode>>()

        override fun readBeforeExecution(context: RequestInterceptorContext<Any>) {
            seen += context.executionContext.operationName to context.executionContext.logMode
        }
    }

    @Test
    fun `transfer clients make one attempt, data clients count uploads, request copies keep the app's retries`() {
        // Given: a client whose configureClient asks for five attempts
        val options = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 5 } } }
        val client = testClient(options = options)
        val clients = client.core.context.clients

        // When
        val data = clients.dataClient("us-east-1", accelerate = false)
        val accelerated = clients.dataClient("us-east-1", accelerate = true)
        val elsewhere = clients.dataClient("eu-west-1", accelerate = false)
        val control = clients.controlClient("us-east-1")
        val controlElsewhere = clients.controlClient("eu-west-1")
        val request = clients.client("us-east-1", accelerate = false)

        // Then: each transfer client is its own copy, made once, with one attempt; the data clients have the
        // interceptor, and the control clients, never accelerated, don't; the request copies keep configureClient's
        // retries and never count (D8)
        data shouldNotBeSameInstanceAs request
        control shouldNotBeSameInstanceAs data
        control shouldNotBeSameInstanceAs request
        clients.dataClient("us-east-1", accelerate = false) shouldBeSameInstanceAs data
        clients.controlClient("us-east-1") shouldBeSameInstanceAs control
        listOf(data, accelerated, elsewhere, control, controlElsewhere).forEach {
            (it.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 1
        }
        listOf(data, accelerated, elsewhere).forEach {
            it.config.interceptors shouldContain TransferProgressInterceptor
        }
        listOf(control, controlElsewhere).forEach {
            it.config.interceptors shouldNotContain TransferProgressInterceptor
            it.config.enableAccelerate shouldBe false
        }
        accelerated.config.enableAccelerate shouldBe true
        elsewhere.config.region shouldBe "eu-west-1"
        controlElsewhere.config.region shouldBe "eu-west-1"
        (request.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 5
        request.config.interceptors shouldNotContain TransferProgressInterceptor
        (client.s3Client.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 5
    }

    @Test
    fun `a data client drops configureClient's timeouts and logs nothing`() {
        // Given: a client whose configureClient sets timeouts and logs bodies
        val clients = testClient(options = timedAndLogged()).core.context.clients

        // When
        val data = clients.dataClient("us-east-1", accelerate = false)

        // Then: a part that takes longer than a request's timeout isn't cut, and nothing is logged, as nothing is of
        // Swift's URLSession transfers: body logging would read a counted body whole before OkHttp sends it
        data.config.attemptTimeout shouldBe null
        data.config.callTimeout shouldBe null
        data.config.logMode shouldBe LogMode.Default
    }

    @Test
    fun `a control client drops configureClient's timeouts and keeps its log mode`() {
        // Given: a client whose configureClient sets timeouts and logs bodies
        val clients = testClient(options = timedAndLogged()).core.context.clients

        // When
        val control = clients.controlClient("us-east-1")

        // Then: no timeout and one attempt, as a data client has, and the app's log mode, bodies included, as Swift's
        // control calls log by its clientLogMode
        control.config.attemptTimeout shouldBe null
        control.config.callTimeout shouldBe null
        (control.config.retryStrategy as StandardRetryStrategy).config.maxAttempts shouldBe 1
        control.config.logMode shouldBe appLogMode
    }

    @Test
    fun `a request copy keeps configureClient's timeouts and log mode`() {
        // Given: a client whose configureClient sets timeouts and logs bodies
        val clients = testClient(options = timedAndLogged()).core.context.clients

        // When
        val request = clients.client("eu-west-1", accelerate = false)

        // Then: all three, for the request APIs
        request.config.attemptTimeout shouldBe 5.seconds
        request.config.callTimeout shouldBe 15.seconds
        request.config.logMode shouldBe appLogMode
    }

    @Test
    fun `data requests run on data clients, which log nothing, and control requests on control clients`() =
        runTest(timeout = 60.seconds) {
            // Given: a client whose configureClient asks for five attempts, logs bodies and records each call's log
            // mode, and an engine that answers every request with a 500, which the SDK retries
            val modes = LogModes()
            val engine = CapturingHttpEngine { s3Response(500) }
            val options = AmplifyS3ClientOptions {
                configureClient {
                    retryStrategy { maxAttempts = 5 }
                    logMode = appLogMode
                    interceptors += modes
                }
            }
            val transport = testClient(options = options, engine = engine).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), "photos/a.jpg", accelerate = false)
            val body = UploadBody.Bytes(ByteArray(10), 0, 10)
            val counter = RecordingCounter(null).counter
            val calls: List<suspend () -> Unit> = listOf(
                { transport.putObject(PutRequest(target, null, emptyMap(), null, 10), body, counter) },
                { transport.uploadPart(PartRequest(target, "u", 1, 10), body, counter) },
                { transport.getObject(GetRequest(target, null, null), MemorySink(), counter) },
                { transport.createMultipartUpload(CreateRequest(target, null, emptyMap(), null)) },
                { transport.completeMultipartUpload(CompleteRequest(target, "u", listOf(CompletedPart(1, "\"a\"")))) },
                { transport.abortMultipartUpload(AbortRequest(target, "u")) },
                { transport.listParts(ListPartsRequest(target, "u"), null) },
                { transport.headObject(HeadRequest(target)) }
            )

            // When: each call is made; each fails with the 500, which doesn't matter here
            calls.forEach { call -> runCatching { call() } }

            // Then: the requests that carry an object's bytes logged nothing, and the others as configureClient says;
            // each was sent once, so none ran on a request client, which logs as a control client does but would have
            // sent it five times
            val control = listOf(
                "CreateMultipartUpload",
                "CompleteMultipartUpload",
                "AbortMultipartUpload",
                "ListParts",
                "HeadObject"
            )
            modes.seen shouldBe listOf("PutObject", "UploadPart", "GetObject").map { it to LogMode.Default } +
                control.map { it to appLogMode }
            engine.requests.size shouldBe calls.size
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
    fun `the process's engine sends each context's transfers through the context's own transport`() =
        runTest(timeout = 60.seconds) {
            // Given: an engine environment built as the process's is, and two clients' contexts, each with an engine of
            // its own that answers every request with an empty 200
            val environment = EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() })
            val engines = List(2) { CapturingHttpEngine() }
            val contexts = engines.map { testClient(engine = it).core.context }
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), "photos/a.jpg", accelerate = false)

            // When: each context's transport, as the environment gives it, sends a GetObject, on its data client, and
            // a HeadObject, on its control client
            contexts.forEach { context ->
                val transport = environment.transports(context)
                transport.getObject(GetRequest(target, null, null), MemorySink(), RecordingCounter(null).counter)
                transport.headObject(HeadRequest(target))
            }

            // Then: the context's SDK transport, one per context, and the device's inspector; each context's engine
            // got its own two requests, so both kinds of transfer client are the context's
            contexts.forEach { context ->
                environment.transports(context) shouldBeSameInstanceAs context.transport
                context.transport.shouldBeInstanceOf<SdkTransport>()
            }
            contexts[1].transport shouldNotBeSameInstanceAs contexts[0].transport
            engines.forEach { engine ->
                engine.requests.map { it.method } shouldBe listOf(HttpMethod.GET, HttpMethod.HEAD)
            }
            environment.inspector.shouldBeInstanceOf<AndroidFileInspector>()
        }
}
