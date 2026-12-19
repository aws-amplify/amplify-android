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

import aws.sdk.kotlin.services.s3.S3Client
import aws.smithy.kotlin.runtime.collections.emptyAttributes
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.JvmDownloadFiles
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.JvmStagingFiles
import com.amplifyframework.storage.s3.client.support.ManualReleaseQueue
import com.amplifyframework.storage.s3.client.support.MultipartFixture.MIB
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.SharedEngine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.eventually
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.headTestObject
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.region
import com.amplifyframework.storage.s3.client.support.s3DeleteResult
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.storage.s3.client.support.withThreads
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.pow
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * close() (§5.16, D38): it detaches the client, idempotent and thread-safe; every API then fails first with the closed
 * error; the calls and transfers it admitted run on with its credentials, an abort they owe after it and a Complete
 * sent again included; its own SDK clients close once its last user is gone; s3Client stays open. The four transfer
 * APIs race it on threads of their own.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class CloseTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val directory = TemporaryFolder()

    // The default bucket's scope, which every test client registers for.
    private val defaultScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)

    @Test
    fun `closing twice, or from 64 threads at once, closes each of the client's own SDK clients once`() =
        runTest(timeout = 30.seconds) {
            // Given: two clients whose SDK clients a spy engine counts, each with copies for another region and for
            // acceleration, their close lanes on this test's scheduler
            val engine = EngineHarness(testScheduler)
            val spies = List(2) { SharedEngine() }
            val clients = spies.map { testClient(engine = it, runtime = engine.runtime) }
            clients.forEach {
                it.core.context.clients.client("eu-west-1", accelerate = false)
                it.core.context.clients.client("us-east-1", accelerate = true)
            }
            spies.forEach { it.shares shouldBe 4 }

            // When: the first is closed twice, the second by 64 threads at once
            clients[0].close()
            clients[0].close()
            withThreads(64) { threads -> racing(threads, 64) { clients[1].close() } }
            testScheduler.advanceUntilIdle()

            // Then: each closed its root copy and both copies, once each, and left s3Client open, which still sends
            spies.forEach { spy ->
                spy.unshares shouldBe 3
                spy.open shouldBe 1
            }
            clients.forEach { it.s3Client.headTestObject() }
            spies.forEach { it.capturing.requests.size shouldBe 1 }

            // And: a later close closes nothing more
            clients.forEach { it.close() }
            testScheduler.advanceUntilIdle()
            spies.forEach { it.unshares shouldBe 3 }
            engine.runtime.shutdownForTests()
        }

    @Test
    fun `every request API fails with the closed error first`() = runTest(timeout = 30.seconds) {
        // Given: a closed client whose credentials and identity ID providers count their calls, and calls each API
        // would refuse on their own: an identity path, a bucket buckets lacks, and options out of range
        val closed = closedClient()
        val client = closed.client
        val path = S3Path.fromIdentityId { "private/$it/photo.jpg" }
        val missing = S3Bucket.fromOutputs("missing")

        // When: every request API and listTransfers is called
        val failures = listOf(
            client.getUrl(path, S3GetUrlOptions { expires = (-1).seconds }),
            client.list(path, S3ListOptions { subpathStrategy = S3SubpathStrategy.exclude("") }),
            client.list(path, S3ListOptions { pageSize = 0 }),
            client.listAll(path, S3ListAllOptions { subpathStrategy = S3SubpathStrategy.exclude("") }),
            client.remove(path, S3RemoveOptions { bucket = missing }),
            client.removeMany(listOf(path), S3RemoveManyOptions { bucket = missing }),
            client.copy(path, path, S3CopyOptions { sourceBucket = missing }),
            client.getProperties(path, S3GetPropertiesOptions { bucket = missing }),
            client.listTransfers(S3ListTransfersOptions { bucket = missing })
        ).map { it.shouldBeFailure().error }

        // Then: each failed with the closed error; nothing was sent, and neither provider asked
        failures.forEach { it.shouldBeClosedError() }
        closed.checkUntouched()
    }

    @Test
    fun `every transfer API returns an operation that failed with the closed error`() = runTest(timeout = 30.seconds) {
        // Given: a closed client whose providers count their calls, and transfers each API would refuse on its own: an
        // identity path, a relative file, a stall timeout of -1 s, a backwards range, and for uploadData once more an
        // empty key, which its path check would refuse before anything is written
        val closed = closedClient()
        val client = closed.client
        val path = S3Path.fromIdentityId { "private/$it/photo.jpg" }
        val local = File(directory.root, "photo.jpg")
        val stall = S3StallTimeout.seconds(-1)
        val backwards = S3ByteRange.closed(first = 10, last = 1)

        // When: every transfer API is called, with the default bucket and with one buckets lacks, as Swift's test does
        val transfers = listOf(null, S3Bucket.fromOutputs("missing")).flatMap { bucket ->
            listOf(
                client.uploadFile(
                    path,
                    File("relative.jpg"),
                    S3UploadFileOptions {
                        this.bucket = bucket
                        progressStallTimeout = stall
                    }
                ),
                client.uploadData(
                    path,
                    ByteArray(10),
                    S3UploadDataOptions {
                        this.bucket = bucket
                        progressStallTimeout = stall
                    }
                ),
                client.uploadData(
                    S3Path.fromString(""),
                    ByteArray(10),
                    S3UploadDataOptions {
                        this.bucket = bucket
                        progressStallTimeout = stall
                    }
                ),
                client.downloadFile(
                    path,
                    local,
                    S3DownloadFileOptions {
                        this.bucket = bucket
                        bytesRange = backwards
                    }
                ),
                client.downloadData(
                    path,
                    S3DownloadDataOptions {
                        this.bucket = bucket
                        bytesRange = backwards
                    }
                )
            ).zip(listOf(null, 10L, 10L, null, null))
        }

        // Then: each had already failed with it when it returned: one failed snapshot at 0 bytes, with uploadData's
        // size, and controls that do nothing
        transfers.size shouldBe 10
        transfers.forEach { (operation, total) ->
            withClue(total) {
                operation.state shouldBe S3TransferState.FAILED
                operation.result().shouldBeFailure().error.shouldBeClosedError()
                operation.progress.toList() shouldBe listOf(S3TransferProgress(0, total, S3TransferState.FAILED))
                operation.pause()
                operation.resume()
                operation.cancel()
                operation.state shouldBe S3TransferState.FAILED
            }
        }

        // And: nothing was sent, neither provider asked, no coordinator built, and nothing written for the downloads
        closed.checkUntouched()
        closed.runtime.registry.all.shouldBeEmpty()
        directory.root.list().orEmpty().toList().shouldBeEmpty()
    }

    @Test
    fun `s3Client keeps working after close, and the engine they share shuts down only once s3Client closes`() =
        runTest(timeout = 30.seconds) {
            // Given: SDK clients that share and close their engine as they do the SDK's default one, and a copy for
            // another region, the client's close lane on this test's scheduler
            val harness = EngineHarness(testScheduler)
            val engine = CapturingHttpEngine()
            val options = AmplifyS3ClientOptions { configureClient { httpClient(engine.managed()) } }
            val client = testClient(options = options, runtime = harness.runtime)
            client.core.context.clients.client("eu-west-1", accelerate = false)

            // When
            client.close()
            testScheduler.advanceUntilIdle()

            // Then: s3Client still sends, and the engine is open: had either of the client's own been closed twice,
            // the engine would have shut down under s3Client
            client.s3Client.headTestObject()
            engine.isShutDown shouldBe false
            engine.requests.size shouldBe 1

            // When: the app closes s3Client too
            client.s3Client.close()

            // Then: the engine shuts down, so neither of the client's own was left open
            eventually { engine.isShutDown } shouldBe true
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a request that started before close runs to its end, and the SDK clients close only after it returns`() =
        runTest(timeout = 30.seconds) {
            // Given: a getProperties whose HeadObject is held, on a client whose SDK clients a spy engine counts and
            // whose close lane is on this test's scheduler
            val harness = EngineHarness(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val spy = SharedEngine(
                CapturingHttpEngine {
                    gate.await()
                    s3Response(200)
                }
            )
            val client = testClient(engine = spy, runtime = harness.runtime)
            val first = async(Dispatchers.Default) { client.getProperties(S3Path.fromString("public/a.txt")) }
            eventually { spy.capturing.requests.size == 1 } shouldBe true

            // When: the client is closed while the HeadObject is held, and a second call starts
            client.close()
            val second = client.getProperties(S3Path.fromString("public/a.txt"))
            testScheduler.advanceUntilIdle()

            // Then: the second failed closed and sent nothing; the first holds its user, so nothing was closed
            second.shouldBeFailure().error.shouldBeClosedError()
            spy.capturing.requests.size shouldBe 1
            client.core.context.userCount shouldBe 1
            spy.unshares shouldBe 0

            // When: the HeadObject returns
            gate.complete(Unit)
            first.await().shouldBeSuccess()
            testScheduler.advanceUntilIdle()

            // Then: its user went back, the last, so the root copy, the client's only one, closed once; s3Client didn't
            client.core.context.userCount shouldBe 0
            spy.unshares shouldBe 1
            spy.open shouldBe 1
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a listAll and a removeMany that started before close send every page and batch`() =
        runTest(timeout = 30.seconds) {
            // Given: a listAll whose first page, marked truncated, is held, and a removeMany of 1,001 paths whose first
            // batch is held
            val listGate = CompletableDeferred<Unit>()
            val removeGate = CompletableDeferred<Unit>()
            val lists = AtomicInteger()
            val removes = AtomicInteger()
            val truncated = "<IsTruncated>true</IsTruncated><NextContinuationToken>t</NextContinuationToken>"
            val engine = CapturingHttpEngine { request ->
                if (request.method == HttpMethod.POST) {
                    if (removes.getAndIncrement() == 0) removeGate.await()
                    s3DeleteResult("")
                } else if (lists.getAndIncrement() == 0) {
                    listGate.await()
                    s3Response(200, listPage(truncated))
                } else {
                    s3Response(200, listPage("<IsTruncated>false</IsTruncated>"))
                }
            }
            val client = testClient(engine = engine)
            val paths = List(1_001) { S3Path.fromString("public/$it.txt") }
            val listed = async(Dispatchers.Default) { client.listAll(S3Path.fromString("public/")) }
            val removed = async(Dispatchers.Default) { client.removeMany(paths) }
            eventually { lists.get() == 1 && removes.get() == 1 } shouldBe true

            // When: the client is closed while both are held, and they are let go
            client.close()
            listGate.complete(Unit)
            removeGate.complete(Unit)

            // Then: each read its second page or sent its second batch, and returned
            listed.await().shouldBeSuccess()
            removed.await().shouldBeSuccess()
            lists.get() shouldBe 2
            removes.get() shouldBe 2
        }

    @Test
    fun `a transfer running at close keeps the closed client's providers, and its SDK clients until it ends`() =
        runTest(timeout = 30.seconds) {
            // Given: clients A and B of one bucket, with credentials of their own and SDK clients counted by spy
            // engines, whose transfers resolve credentials through their own context's SDK clients, as the SDK
            // transport signs with them; A's identity ID provider is held, and so is its upload's first attempt
            val held = ConcurrentHashMap.newKeySet<ServiceContext>()
            val gate = CompletableDeferred<Unit>()
            val used = ConcurrentLinkedQueue<String>()
            val harness = EngineHarness(testScheduler, transports = { SigningTransport(it, held, gate, used) })
            val spyA = SharedEngine()
            val spyB = SharedEngine()
            val identityGate = CompletableDeferred<Unit>()
            val identityIds = AtomicInteger()
            val identity = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider {
                    identityIds.incrementAndGet()
                    identityGate.await()
                    "us-east-1:a"
                }
            }
            val a = testClient(
                options = identity,
                engine = spyA,
                runtime = harness.runtime,
                credentials = credentialsOf("AKIDCLIENTA")
            )
            held += a.core.context
            val path = S3Path.fromIdentityId { "private/$it/a.txt" }
            val upload = harness.submit(TestTransferMachine(harness.log, resolves = path), context = a.core.context)
            testScheduler.advanceUntilIdle()

            // When: A is closed and B is created, and then A's identity ID provider answers
            a.close()
            val b = testClient(engine = spyB, runtime = harness.runtime, credentials = credentialsOf("AKIDCLIENTB"))
            identityGate.complete(Unit)
            testScheduler.advanceUntilIdle()

            // Then: A's upload resolved its key with A's provider, and it and its held attempt hold A's last users, so
            // nothing of A's is closed, though A's APIs fail
            identityIds.get() shouldBe 1
            a.core.context.userCount shouldBe 2
            spyA.unshares shouldBe 0
            a.getProperties(S3Path.fromString("public/a.txt")).shouldBeFailure().error.shouldBeClosedError()

            // When: A's upload is paused and resumed, so its next attempt resolves credentials again, and B uploads
            upload.operation.pause()
            testScheduler.advanceUntilIdle()
            upload.operation.resume()
            testScheduler.advanceUntilIdle()
            val fromB = harness.submit(harness.machine(), context = b.core.context)
            testScheduler.advanceUntilIdle()

            // Then: A's upload completed with A's credentials, and B's with B's
            upload.operation.result().shouldBeSuccess()
            fromB.operation.result().shouldBeSuccess()
            used.toList() shouldBe listOf("AKIDCLIENTA", "AKIDCLIENTB")

            // And: A's upload, delivered, gave back its user, and its attempt A's last one, so A's root copy and data
            // client closed once each and A hands out no SDK client; B's are open, and so are both s3Clients
            testScheduler.advanceUntilIdle()
            a.core.context.userCount shouldBe 0
            spyA.unshares shouldBe 2
            spyA.open shouldBe 1
            shouldThrow<AmplifyS3ConfigurationException> { a.core.context.clients.dataClient("us-east-1", false) }
            spyB.unshares shouldBe 0
            a.s3Client.headTestObject()
            b.s3Client.headTestObject()
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a closed client's file download and upload run on, and its SDK clients close once both are delivered`() =
        runTest(timeout = 30.seconds) {
            // Given: a client whose SDK clients a spy engine counts, closing on this test's scheduler, its transfers
            // sent through the harness's fake transport; its downloadFile's GetObject holds after half the body, and
            // its uploadFile's PutObject is held
            val harness = EngineHarness(testScheduler)
            val spy = SharedEngine()
            val client = testClient(engine = spy, runtime = harness.runtime)
            val context = client.core.context
            val bytes = objectBytes(1_000)
            val getGate = CompletableDeferred<Unit>()
            val putGate = CompletableDeferred<Unit>()
            harness.transport.script(GET, servesHeld(wholeObject(1_000), bytes, before = 500, gate = getGate))
            harness.transport.script(PUT, waitsFor(putGate, putSucceeds()))
            val local = File(directory.root, "video.mp4")
            val source = File(directory.root, "photo.jpg").apply { writeBytes(ByteArray(10)) }
            val download = client.downloadFile(S3Path.fromString("public/video.mp4"), local)
            val upload = client.uploadFile(S3Path.fromString("public/photo.jpg"), source)
            testScheduler.advanceUntilIdle()

            // When: the client is closed while both requests are held
            client.close()
            testScheduler.advanceUntilIdle()

            // Then: each transfer and each request holds a user, so nothing is closed
            context.userCount shouldBe 4
            spy.unshares shouldBe 0

            // When: the GetObject's body ends
            getGate.complete(Unit)
            testScheduler.advanceUntilIdle()

            // Then: the download moved its file and was delivered, giving back its users, its result not yet taken
            download.state shouldBe S3TransferState.COMPLETED
            local.readBytes().contentEquals(bytes) shouldBe true
            context.userCount shouldBe 2
            spy.unshares shouldBe 0

            // When: the PutObject returns
            putGate.complete(Unit)
            testScheduler.advanceUntilIdle()

            // Then: the upload, delivered, gave back the last users, so the root copy closed once, before either
            // result was taken; s3Client didn't close
            upload.state shouldBe S3TransferState.COMPLETED
            context.userCount shouldBe 0
            spy.unshares shouldBe 1
            spy.open shouldBe 1
            download.result().shouldBeSuccess()
            upload.result().shouldBeSuccess()
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a client the GC collects without close is closed at the next poll, and its context is never offered`() =
        runTest(timeout = 30.seconds) {
            // Given: the scope's coordinator, a client kept referenced, and the context of one nothing references
            val harness = EngineHarness(testScheduler)
            val coordinator = harness.runtime.registry.coordinator(defaultScope)
            val kept = testClient(runtime = harness.runtime)
            val (context, reference) = contextOfAnUnreferencedClient(harness.runtime)

            // When: the GC collects that client
            collectGarbageUntil { reference.get() == null }

            // Then: before any poll, its context, not yet closed and still registered, binds nothing
            context.isClosed shouldBe false
            harness.runtime.registry.contexts(defaultScope) shouldContain context
            context.acquireForBind() shouldBe false

            // When: the coordinator takes an input, after which it polls
            val offered = coordinator.snapshot().contexts

            // Then: it was offered to no rebuilt transfer, and the kept client's was
            offered shouldNotContain context
            offered shouldBe listOf(kept.core.context)

            // And: a poll closed it as close() does, leaving it registered, once its reference was queued, for which
            // more inputs wait; the kept client's is open
            pollUntil({ context.isClosed }) { coordinator.snapshot() } shouldBe true
            context.acquire() shouldBe false
            harness.runtime.registry.contexts(defaultScope) shouldContain context
            kept.core.context.isClosed shouldBe false
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a released client's context is closed`() = runTest(timeout = 30.seconds) {
        // Given: a client that nothing references, whose SDK clients a spy engine counts, closing on this test's
        // scheduler, and its upload, held at its attempt
        val harness = EngineHarness(testScheduler)
        val spy = SharedEngine()
        val gate = CompletableDeferred<Unit>()
        harness.transport.script(PUT, waitsFor(gate, putSucceeds()))
        val (context, reference) = contextOfAnUnreferencedClient(harness.runtime, spy)
        val upload = harness.submit(harness.machine(), context = context)
        testScheduler.advanceUntilIdle()

        // When: the GC collects the client while its upload runs, and another client is built, which polls, or more
        // until the client's reference is queued for a poll to find
        collectGarbageUntil { reference.get() == null }
        eventually(5.seconds) {
            testClient(runtime = harness.runtime)
            context.isClosed
        } shouldBe true

        // Then: its context is closed and still registered, and its upload and attempt hold it, so nothing is closed
        harness.runtime.registry.contexts(defaultScope) shouldContain context
        context.userCount shouldBe 2
        testScheduler.advanceUntilIdle()
        spy.unshares shouldBe 0

        // When: the upload completes
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        // Then: delivered, it gave its user back, and its attempt its own, the last, so the client's root copy closed
        // once, and its s3Client didn't
        upload.operation.result().shouldBeSuccess()
        context.userCount shouldBe 0
        spy.unshares shouldBe 1
        spy.open shouldBe 1
        harness.runtime.shutdownForTests()
    }

    @Test
    fun `a client released without close goes with its context, and unregisters nothing`() =
        runTest(timeout = 30.seconds) {
            // Given: a client with a copy of each kind, whose SDK clients a spy engine counts, that nothing but its
            // s3Client references, which the app keeps
            val harness = EngineHarness(testScheduler)
            val spy = SharedEngine()
            val released = releasedClient(harness.runtime, spy)
            spy.shares shouldBe 5
            val registrations = harness.runtime.registry.entryCount

            // When: the GC collects the client
            collectGarbageUntil { released.client.get() == null && released.context.get() == null }

            // Then: its context went with it, as Swift's does, and its SDK clients with it, unclosed: the scope has no
            // live context, though the registration is still counted; s3Client is open, and still sends
            harness.runtime.registry.contexts(defaultScope).shouldBeEmpty()
            harness.runtime.registry.entryCount shouldBe registrations
            spy.unshares shouldBe 0
            released.s3Client.headTestObject()
            spy.capturing.requests.size shouldBe 1

            // When: another client is built, whose registration sweeps the registry, and the runtime polls, until the
            // collected client's reference is queued
            val next = testClient(runtime = harness.runtime)
            eventually(5.seconds) {
                harness.runtime.collectedClients.closeCollected()
                harness.runtime.collectedClients.size == 1
            } shouldBe true
            testScheduler.advanceUntilIdle()

            // Then: only that sweep dropped the registration, as the new client's was added, and the poll let go of
            // the reference and closed nothing; the new client is open
            harness.runtime.registry.entryCount shouldBe registrations
            spy.unshares shouldBe 0
            next.core.context.isClosed shouldBe false
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a client whose providers capture the object holding it is collected with that object, closed or not`() =
        runTest(timeout = 30.seconds) {
            // Given: app objects that each hold a client, and whose credentials or identity ID provider reads one of
            // the object's own properties, so it captures the object; of each kind, one client is closed, one isn't
            val harness = EngineHarness(testScheduler)
            val sessions = listOf(false, true).flatMap { throughIdentity ->
                listOf(true, false).map { close -> droppedSession(harness.runtime, throughIdentity, close) }
            }
            // The closed clients' SDK clients close on the test's scheduler, whose close task holds them until it runs.
            testScheduler.advanceUntilIdle()
            harness.runtime.collectedClients.size shouldBe 4

            // When: the app has let go of every object, and the GC runs
            // Then: each object, its client and the client's context were collected, since the runtime pins none
            collectGarbageUntil { sessions.all { it.isCollected } }

            // And: the runtime's polls let go of every reference, and the scope has no live context
            eventually(5.seconds) {
                harness.runtime.collectedClients.closeCollected()
                harness.runtime.collectedClients.size == 0
            } shouldBe true
            harness.runtime.registry.contexts(defaultScope).shouldBeEmpty()
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `a closed client's transfer clients close once, only after the transfers that use them have ended`() =
        runTest(timeout = 30.seconds) {
            // Given: a client on a runtime of its own, whose transfers send through the SDK transport and whose SDK
            // clients a spy engine counts; its downloadData's GetObject, sent on a data client, and an abort it
            // started, sent on a control client, are held
            val getGate = CompletableDeferred<Unit>()
            val abortGate = CompletableDeferred<Unit>()
            val spy = SharedEngine(
                CapturingHttpEngine { request ->
                    when (request.method) {
                        HttpMethod.GET -> {
                            getGate.await()
                            s3Response(200, "hello", mapOf("ETag" to "\"etag-1\"", "Content-Length" to "5"))
                        }
                        HttpMethod.DELETE -> {
                            abortGate.await()
                            s3Response(204)
                        }
                        else -> s3Response(200)
                    }
                }
            )
            val runtime = isolatedRuntime()
            val client = testClient(engine = spy, runtime = runtime)
            val context = client.core.context
            val download = client.downloadData(S3Path.fromString("public/a.txt"))
            val aborted = submitAborting(runtime, context)
            eventually { spy.capturing.requests.size == 2 } shouldBe true
            spy.shares shouldBe 4

            // When: the client is closed while both are held
            client.close()

            // Then: the download and its GetObject each hold a user, and the abort two, its run's and its try's, so
            // nothing is closed
            context.userCount shouldBe 4
            spy.unshares shouldBe 0

            // When: the GetObject answers
            getGate.complete(Unit)

            // Then: the download completed and gave back its users, but the abort holds its own, so still nothing
            download.result().shouldBeSuccess().data.data.decodeToString() shouldBe "hello"
            aborted.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            eventually { context.userCount == 2L } shouldBe true
            spy.unshares shouldBe 0

            // When: the abort answers
            abortGate.complete(Unit)

            // Then: the root copy, the data client and the control client each closed once, after the last use;
            // s3Client is open, and still sends
            withContext(Dispatchers.Default) { withTimeout(10.seconds) { context.clients.awaitClosed() } }
            spy.unshares shouldBe 3
            spy.open shouldBe 1
            client.s3Client.headTestObject()
            runtime.shutdownForTests()
        }

    @Test
    fun `an uploadData started before close keeps the key its identity resolved to, asking the provider once`() =
        runTest(timeout = 30.seconds) {
            // Given: a client whose identity ID provider answers "us-east-1:a" and counts its calls, and whose SDK
            // clients a spy engine counts, closing on this test's scheduler, its transfers sent through the harness's
            // fake transport, whose PutObject notes the users as it is sent; its uploadData of 10 bytes to
            // private/<identity ID>/notes.txt has asked the provider, and its staging is held before it writes anything
            val staged = CompletableDeferred<Unit>()
            val harness = EngineHarness(testScheduler, directory = directory.root, runEffect = { request ->
                if (request is EffectRequest.Stage) staged.await()
                perform(request)
            })
            val users = mutableListOf<Long>()
            val identity = AtomicReference("us-east-1:a")
            val asks = AtomicInteger()
            val spy = SharedEngine()
            val client = testClient(
                engine = spy,
                runtime = harness.runtime,
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        asks.incrementAndGet()
                        identity.get()
                    }
                }
            )
            val context = client.core.context
            harness.transport.script(PUT, {
                users += context.userCount
                PutOutcome("\"etag\"", null)
            })
            val upload = client.uploadData(S3Path.fromIdentityId { "private/$it/notes.txt" }, objectBytes(10))
            testScheduler.runCurrent()
            asks.get() shouldBe 1
            harness.stagedFiles(defaultScope).shouldBeEmpty()

            // When: the client is closed, and the provider then answers "us-east-1:b"
            client.close()
            identity.set("us-east-1:b")

            // Then: the upload holds its user and its staging none, as Swift's stageData carries no context, so
            // nothing is closed
            context.userCount shouldBe 1
            spy.unshares shouldBe 0

            // When: the staging goes on, and S3 takes the PutObject of the staged copy
            staged.complete(Unit)
            testScheduler.advanceUntilIdle()

            // Then: the PutObject and the result have the first identity's key, and the provider was asked once
            val key = "private/us-east-1:a/notes.txt"
            val put = harness.transport.calls.single()
            (put.request as PutRequest).target.key shouldBe key
            upload.result().shouldBeSuccess().data.item.path shouldBe key
            asks.get() shouldBe 1

            // And: the PutObject sent the staged file with the upload's user and one of its own, as every attempt does
            put.region.file.name shouldBe "${upload.transferId}.data"
            users shouldBe listOf(2L)

            // And: delivered, it gave back the last user, so the root copy closed once; s3Client didn't
            context.userCount shouldBe 0
            spy.unshares shouldBe 1
            spy.open shouldBe 1
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `an abort owed after close is sent, and sent again, with the closed client's credentials`() =
        runTest(timeout = 30.seconds) {
            // Given: a client with credentials of its own, on a runtime of its own whose retries jitter by one half,
            // its transfers sent through the SDK transport and its SDK clients counted by a spy engine; S3 answers its
            // first AbortMultipartUpload with 500 InternalError and takes the second, each recorded with its
            // Authorization header and the users held as it arrives; and a transfer of its, admitted before close,
            // that aborts a multipart upload of its own and ends at a cancel
            val aborts = ConcurrentLinkedQueue<Pair<String, Long>>()
            // The closed client's context, whose users each abort counts as it arrives.
            val counted = AtomicReference<ServiceContext>()
            val spy = SharedEngine(
                CapturingHttpEngine { request ->
                    if (request.method == HttpMethod.DELETE) {
                        aborts += request.authorization to counted.get().userCount
                        when (aborts.size) {
                            1 -> s3Response(500, s3ErrorXml("InternalError", "Retry."))
                            else -> s3Response(204)
                        }
                    } else {
                        s3Response(200)
                    }
                }
            )
            val runtime = TransferRuntime(
                EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() }, random = fixedRandom(0.5))
            )
            val client = testClient(engine = spy, runtime = runtime, credentials = credentialsOf("AKIDCLOSED"))
            val context = client.core.context
            counted.set(context)
            val upload = submitAborting(runtime, context, at = TransferEvent.Command(TransferCommand.CANCEL))

            // When: the client is closed, and the transfer is then cancelled, so it owes the abort after the close
            client.close()
            upload.cancel()

            // Then: the transfer ended cancelled, and the abort went twice, the second once its 0.25 s backoff ended,
            // each signed with the closed client's credentials; the second held its run's user and its own alone
            upload.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            eventually { aborts.size == 2 } shouldBe true
            aborts.forEach { (authorization, _) -> authorization shouldContain "Credential=AKIDCLOSED/" }
            aborts.first().second shouldBeGreaterThanOrEqual 2L
            aborts.last().second shouldBe 2L

            // And: once the second cleared the upload, the root copy and the control client the abort made after the
            // close each closed once, after their last user; s3Client is open, and still sends
            withContext(Dispatchers.Default) { withTimeout(10.seconds) { context.clients.awaitClosed() } }
            context.userCount shouldBe 0
            spy.unshares shouldBe 2
            spy.open shouldBe 1
            client.s3Client.headTestObject()
            runtime.shutdownForTests()
        }

    @Test
    fun `a closed client's multipart upload sends its Complete again, each time with a user of its own`() =
        runTest(timeout = 30.seconds) {
            // Given: a client whose threshold is 100 bytes and whose SDK clients a spy engine counts, closing on this
            // test's scheduler, its transfers sent through the harness's fake transport with a jitter of one half; its
            // upload of a file of two parts, whose Complete gets no response twice, then succeeds, the users counted as
            // each Complete is sent
            val harness = EngineHarness(testScheduler, random = fixedRandom(0.5))
            val spy = SharedEngine()
            val client = testClient(
                engine = spy,
                runtime = harness.runtime,
                options = AmplifyS3ClientOptions { multipartUploadThreshold = 100 }
            )
            val context = client.core.context
            val users = mutableListOf<Long>()
            val counted = { answer: Answer ->
                val then: Answer = {
                    users += context.userCount
                    answer(this)
                }
                then
            }
            harness.transport.script(CREATE, created())
            harness.transport.script(UPLOAD_PART, partUploaded, partUploaded)
            harness.transport.script(
                COMPLETE,
                counted(throwing(droppedConnection())),
                counted(throwing(droppedConnection())),
                counted(completed())
            )
            val local = sparseFile(directory.root, "video.mov", 5 * MIB + 1)
            val upload = client.uploadFile(S3Path.fromString("public/video.mov"), local)

            // When: the client is closed as the upload starts, and the Complete's backoffs pass
            client.close()
            testScheduler.advanceUntilIdle()

            // Then: the upload completed after the close, each Complete sent with the upload's user and one of its own
            upload.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
            harness.transport.callsOf(COMPLETE).size shouldBe 3
            users shouldBe listOf(2L, 2L, 2L)

            // And: delivered, it gave back the last user, so the root copy closed once; s3Client didn't
            context.userCount shouldBe 0
            spy.unshares shouldBe 1
            spy.open shouldBe 1
            harness.runtime.shutdownForTests()
        }

    @Test
    fun `each transfer API racing close on a thread of its own is admitted or fails closed, and never lost`() =
        runTest(timeout = 50.seconds) {
            // Given: a runtime on real lanes whose stores keep their records in memory, whose scopes' files are in this
            // test's directory, and whose transport for each client is a fake of the round's own, scripted with two
            // PutObjects and two GetObjects of 10 bytes, which uses the client's SDK clients before and after each
            // request, as the SDK transport does; and a file of 10 bytes to upload
            val roundTransports = ConcurrentHashMap<ServiceContext, FakeTransport>()
            val violations = ConcurrentLinkedQueue<String>()
            val runtime = TransferRuntime(
                EngineEnvironment(
                    stores = { _, _ -> InMemoryTransferStore() },
                    locations = { scope -> TransferStoreLocation(directory.root, scope.hash16) },
                    transports = { context -> UsingTransport(context, roundTransports.getValue(context), violations) },
                    inspector = JvmFileInspector,
                    downloadFiles = JvmDownloadFiles(),
                    stagingFiles = JvmStagingFiles(),
                    releaseQueues = { ManualReleaseQueue() }
                )
            )
            val local = File(directory.root, "photo.jpg").apply { writeBytes(objectBytes(10)) }
            var admitted = 0
            var refused = 0

            withThreads(5) { threads ->
                repeat(RACE_ROUNDS) { round ->
                    // Given: a new client whose SDK clients a spy engine counts, and the round's transport
                    val spy = SharedEngine()
                    val client = testClient(engine = spy, runtime = runtime)
                    val context = client.core.context
                    val transport = FakeTransport().apply {
                        script(PUT, putSucceeds(), putSucceeds())
                        script(GET, serves(wholeObject(10), objectBytes(10)), serves(wholeObject(10), objectBytes(10)))
                    }
                    roundTransports[context] = transport
                    val destination = File(directory.root, "$round.jpg")
                    val calls = listOf(
                        { Raced("public/a.jpg", client.uploadFile(S3Path.fromString("public/a.jpg"), local)) },
                        {
                            val data = objectBytes(10)
                            Raced("public/b.jpg", client.uploadData(S3Path.fromString("public/b.jpg"), data), 10)
                        },
                        { Raced("public/c.jpg", client.downloadFile(S3Path.fromString("public/c.jpg"), destination)) },
                        { Raced("public/d.jpg", client.downloadData(S3Path.fromString("public/d.jpg"))) }
                    )

                    // When: four threads each call one transfer API at a time the round's racers share, and a fifth,
                    // made first in some rounds, last in others and in between in the rest, as Swift's is, closes the
                    // client 0 to 0.9 ms after it, each of 20 delays in turn, so that some closes come between an API's
                    // closed check and its submit, on a slow or busy runner too
                    val closer = (round / 20) % 5
                    val start = AtomicLong()
                    val raced = racing(threads, 5) { index ->
                        start.compareAndSet(0, System.nanoTime() + 50_000)
                        if (index == closer) {
                            val closeAt = start.get() + CLOSE_DELAYS[round % 20]
                            while (System.nanoTime() < closeAt) Thread.onSpinWait()
                            client.close()
                            null
                        } else {
                            while (System.nanoTime() < start.get()) Thread.onSpinWait()
                            calls[if (index < closer) index else index - 1]()
                        }
                    }.filterNotNull()

                    // Then: each completed, or had already failed with the closed error when it returned, its one
                    // snapshot failed at 0 bytes, of 10 for uploadData and of no total for the others; none failed
                    // otherwise or hung
                    val completed = mutableListOf<String>()
                    raced.forEach { call ->
                        withClue("${call.key} in round $round") {
                            val result = withContext(Dispatchers.Default) {
                                withTimeout(30.seconds) { call.operation.result() }
                            }
                            when (result) {
                                is Result.Success -> {
                                    call.stateOnReturn shouldNotBe S3TransferState.FAILED
                                    completed += call.key
                                    admitted++
                                }
                                is Result.Failure -> {
                                    result.error.shouldBeClosedError()
                                    call.stateOnReturn shouldBe S3TransferState.FAILED
                                    call.operation.progress.toList() shouldBe
                                        listOf(S3TransferProgress(0, call.refusedTotal, S3TransferState.FAILED))
                                    refused++
                                }
                            }
                        }
                    }

                    // And: the round's transport got exactly one request for each transfer that completed and none
                    // other, so none that failed closed ran; no admitted transfer met its SDK clients closed, and they
                    // closed once their last user went, s3Client left open
                    runtime.registry.coordinator(defaultScope).quiesce()
                    withClue("round $round") {
                        transport.calls.map { it.key }.sorted() shouldBe completed.sorted()
                        violations.shouldBeEmpty()
                        withContext(Dispatchers.Default) { withTimeout(10.seconds) { context.clients.awaitClosed() } }
                        context.userCount shouldBe 0
                        spy.open shouldBe 1
                    }
                    roundTransports.remove(context)
                }
            }

            // And: both outcomes happened, and the scope kept one coordinator
            admitted shouldBeGreaterThan 0
            refused shouldBeGreaterThan 0
            runtime.registry.all.size shouldBe 1
            runtime.shutdownForTests()
        }

    // A client's context and a weak reference to the client, from a frame of its own, so nothing references the client.
    private fun contextOfAnUnreferencedClient(
        runtime: TransferRuntime,
        engine: HttpClientEngine = CapturingHttpEngine()
    ): Pair<ServiceContext, WeakReference<*>> {
        val client = testClient(engine = engine, runtime = runtime)
        return client.core.context to WeakReference(client)
    }

    // A client the app let go of but for its s3Client: weak references to it and its context, which has a copy of each
    // kind, made in a frame of its own.
    private class Released(
        val client: WeakReference<*>,
        val context: WeakReference<ServiceContext>,
        val s3Client: S3Client
    )

    private fun releasedClient(runtime: TransferRuntime, engine: HttpClientEngine): Released {
        val client = testClient(engine = engine, runtime = runtime)
        client.core.context.clients.client("eu-west-1", accelerate = false)
        client.core.context.clients.dataClient("us-east-1", accelerate = false)
        client.core.context.clients.controlClient("us-east-1")
        return Released(WeakReference(client), WeakReference(client.core.context), client.s3Client)
    }

    // An app object that holds its client, whose credentials provider, or else identity ID provider, reads one of the
    // object's own properties, so its lambda captures the object, as `{ auth.credentials() }` in a class would.
    private class Session(runtime: TransferRuntime, throughIdentity: Boolean) {
        private val accessKeyId = "AKIDEXAMPLE"
        private val identityId = "us-east-1:abcd"
        val client = if (throughIdentity) {
            testClient(
                runtime = runtime,
                options = AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { identityId } }
            )
        } else {
            testClient(
                runtime = runtime,
                credentials = AwsCredentialsProvider { AwsCredentials.Static(accessKeyId, "secret") }
            )
        }
    }

    // Weak references to a session the app let go of, its client and the client's context.
    private class Dropped(
        private val session: WeakReference<*>,
        private val client: WeakReference<*>,
        private val context: WeakReference<*>
    ) {
        val isCollected: Boolean
            get() = session.get() == null && client.get() == null && context.get() == null
    }

    // A [Session], its client closed when [close], made in a frame of its own, so nothing references it.
    private fun droppedSession(runtime: TransferRuntime, throughIdentity: Boolean, close: Boolean): Dropped {
        val session = Session(runtime, throughIdentity)
        if (close) session.client.close()
        val client = session.client
        return Dropped(WeakReference(session), WeakReference(client), WeakReference(client.core.context))
    }

    // A closed client whose credentials and identity ID providers count their calls, on a runtime of its own.
    private fun closedClient(): ClosedClient {
        val engine = CapturingHttpEngine()
        val credentials = CountingCredentials()
        val identityIds = AtomicInteger()
        val runtime = isolatedRuntime()
        val options = AmplifyS3ClientOptions {
            identityIdProvider = IdentityIdProvider {
                identityIds.incrementAndGet()
                "us-east-1:abcd"
            }
        }
        val client = testClient(engine = engine, runtime = runtime, credentials = credentials, options = options)
        client.close()
        return ClosedClient(client, runtime, engine, credentials, identityIds)
    }

    private class ClosedClient(
        val client: AmplifyS3Client,
        val runtime: TransferRuntime,
        private val engine: CapturingHttpEngine,
        private val credentials: CountingCredentials,
        private val identityIds: AtomicInteger
    ) {
        // Nothing was sent, and neither provider was asked.
        fun checkUntouched() {
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityIds.get() shouldBe 0
        }
    }

    // Submits, with [context], a transfer that [at] its start, or another event, aborts a multipart upload and is
    // cancelled, to the coordinator of the default scope in [runtime], as a cancelled multipart upload does; returns
    // its operation.
    private fun submitAborting(
        runtime: TransferRuntime,
        context: ServiceContext,
        at: TransferEvent = TransferEvent.Start
    ): S3Operation<S3UploadResult> {
        val coordinator = runtime.registry.coordinator(defaultScope)
        val target = ObjectTarget(defaultScope, "public/b.txt", accelerate = false)
        val machine = ScriptedMachine { event ->
            if (event == at) {
                listOf(
                    TransferAction.AbortUpload(AbortRequest(target, "upload-1")),
                    TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                )
            } else {
                emptyList()
            }
        }
        val handle = TransferHandle<S3UploadResult>(
            machine.id,
            EngineHarness.WAITING,
            coordinator.control,
            runtime.environment.delivery
        )
        val operation = S3Operation(handle)
        coordinator.submit(TransferRequest(machine.id, null, machine, HandleRef.upload(handle), operation, context))
        return operation
    }

    // A failure means the JVM ignored System.gc(), or something still references the client.
    private fun collectGarbageUntil(done: () -> Boolean) {
        repeat(50) {
            System.gc()
            Thread.sleep(10)
            if (done()) return
        }
        fail("50 collections didn't collect a client that nothing references.")
    }

    // Gives the coordinator [input] until [done], for at most 5 s: the JVM queues a collected client's reference on a
    // thread of its own, after the collection, so a poll can come before it is there.
    private suspend fun pollUntil(done: () -> Boolean, input: suspend () -> Unit): Boolean {
        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (!done()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(1)
            input()
        }
        return true
    }

    private fun credentialsOf(accessKeyId: String) =
        AwsCredentialsProvider<AwsCredentials> { AwsCredentials.Static(accessKeyId, "secret") }

    // A ListObjectsV2 page holding [elements].
    private fun listPage(elements: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ListBucketResult>$elements</ListBucketResult>"

    private companion object {
        // The race's rounds, as Swift's: each place of the closer comes 40 times, each delay of its close ten times.
        const val RACE_ROUNDS = 200

        // 0, then 5 µs up by a third each to 0.9 ms, so that on fast and slow runners alike some closes come before
        // an API's submit and some after it.
        val CLOSE_DELAYS = List(20) { if (it == 0) 0L else (5_000 * (4.0 / 3).pow(it - 1)).toLong() }
    }

    private fun AmplifyS3Exception.shouldBeClosedError() {
        shouldBeInstanceOf<AmplifyS3ConfigurationException>()
        message shouldBe "This AmplifyS3Client is closed."
        recoverySuggestion shouldBe "Create a new AmplifyS3Client, and use it instead of this one."
        cause.shouldBeNull()
    }

    // A transfer API's operation from the race with close(), with its key, its state when the API returned, and the
    // total of its one snapshot if it failed closed.
    private class Raced(val key: String, val operation: S3Operation<*>, val refusedTotal: Long? = null) {
        val stateOnReturn: S3TransferState = operation.state
    }

    // The key a fake transport's PutObject or GetObject was for.
    private val FakeTransport.Call.key: String
        get() = when (val sent = request) {
            is PutRequest -> sent.target.key
            is GetRequest -> sent.target.key
            else -> error("The race sends only PutObject and GetObject.")
        }

    /**
     * [delegate], which uses [context]'s data client for the request's region before and after each PutObject and
     * GetObject, as the SDK transport signs with it; a lookup [context]'s closed cache refuses is a violation.
     */
    private class UsingTransport(
        private val context: ServiceContext,
        private val delegate: FakeTransport,
        private val violations: MutableCollection<String>
    ) : TransferTransport by delegate {
        override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome {
            use(request.target)
            return delegate.putObject(request, body, counter).also { use(request.target) }
        }

        override suspend fun getObject(request: GetRequest, sink: DownloadSink, counter: ProgressCounter): GetOutcome {
            use(request.target)
            return delegate.getObject(request, sink, counter).also { use(request.target) }
        }

        private fun use(target: ObjectTarget) {
            try {
                context.clients.dataClient(target.scope.region, target.accelerate)
            } catch (e: AmplifyS3ConfigurationException) {
                violations += "A request for ${target.key} found its SDK clients closed."
            }
        }
    }

    /**
     * A transport for [context] whose PutObject resolves credentials through the context's own data client for its
     * region, as the SDK transport signs with it, records the access key ID in [used], and succeeds; a context in
     * [held] waits at [gate] first, once.
     */
    private class SigningTransport(
        private val context: ServiceContext,
        private val held: MutableSet<ServiceContext>,
        private val gate: CompletableDeferred<Unit>,
        private val used: MutableCollection<String>
    ) : TransferTransport {
        override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome {
            if (held.remove(context)) gate.await()
            val client = context.clients.dataClient(request.target.scope.region, request.target.accelerate)
            used += client.config.credentialsProvider.resolve(emptyAttributes()).accessKeyId
            return PutOutcome("\"etag\"", null)
        }

        override suspend fun uploadPart(request: PartRequest, body: UploadBody, counter: ProgressCounter): String =
            error("Not used.")

        override suspend fun getObject(request: GetRequest, sink: DownloadSink, counter: ProgressCounter): GetOutcome =
            error("Not used.")

        override suspend fun createMultipartUpload(request: CreateRequest): String = error("Not used.")

        override suspend fun completeMultipartUpload(request: CompleteRequest): CompleteOutcome = error("Not used.")

        override suspend fun abortMultipartUpload(request: AbortRequest) = error("Not used.")

        override suspend fun listParts(request: ListPartsRequest, marker: Int?): PartsPage = error("Not used.")

        override suspend fun headObject(request: HeadRequest): HeadOutcome = error("Not used.")
    }
}
