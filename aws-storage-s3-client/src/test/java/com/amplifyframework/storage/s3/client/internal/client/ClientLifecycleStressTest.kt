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
package com.amplifyframework.storage.s3.client.internal.client

import android.content.Context
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.MachineLog
import com.amplifyframework.storage.s3.client.support.ManualReleaseQueue
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Real-thread stress of a client's lifecycle and its context's one atomic word (§7 rule 4; SW-C1's shape, §5.23):
 * close() racing submits, request calls and binds, in odd rounds with a transfer's request held in flight, and in even
 * rounds with no other user, so the close or the last racer's release closes the SDK clients mid-race. Kotlin has no
 * thread sanitizer, so the races run on real threads, the coordinator's lanes included.
 */
class ClientLifecycleStressTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults())
    private val violations = ConcurrentLinkedQueue<String>()
    private val log = MachineLog()
    private val held = HeldPut()

    @Test
    fun `a transfer racing close is admitted or fails closed and never lost`() = runTest(timeout = 50.seconds) {
        // Given: one runtime on real lanes, its coordinator for the scope built once and its one store counting
        // its opens, whose transfers' requests use their context's SDK client, as the SDK transport will
        val store = RecordingTransferStore()
        val stores = AtomicInteger()
        val runtime = TransferRuntime(
            EngineEnvironment(
                stores = { _, _ ->
                    stores.incrementAndGet()
                    store
                },
                transports = { context -> UsingTransport(context) },
                releaseQueues = { ManualReleaseQueue() }
            )
        )
        val coordinator = runtime.registry.coordinator(photos)
        val appContext = mockk<Context>()
        var admitted = 0
        var refused = 0

        withThreads(64) { threads ->
            repeat(ROUNDS) { round ->
                // Given: a new client whose root copy counts its closes and closes inline, so a close that came
                // early is seen by the use it came under; in odd rounds, its persisted upload, admitted and held
                // once its request is under way; in even rounds, no user before the race
                val root = ClosingRoot()
                val context = ServiceContext(
                    settings = settings,
                    identityIdProvider = null,
                    clients = SdkClientCache(root, settings.configuration.region),
                    closeOn = Inline,
                    logger = RecordingLogger()
                )
                val lifecycle = ClientLifecycle(context)
                val core = ClientCore(appContext, context, lifecycle, ClientDependencies(), runtime)
                val gate = held.hold()
                val inFlight = if (round % 2 == 1) {
                    submit(coordinator, context, persists = true, key = HeldPut.KEY).also {
                        withContext(Dispatchers.Default) { withTimeout(30.seconds) { held.reached.await() } }
                    }
                } else {
                    null
                }

                // When: 64 threads at once: one closes the client, and of the other 63, 21 submit, 21 make a call,
                // and 21 bind as a rebuilt transfer does, the closer's thread changing from round to round
                val closer = round % 64
                val outcomes = racing(threads, 64) { index ->
                    // The racers but the closer, numbered from 0, so each kind gets 21 of them.
                    val slot = if (index > closer) index - 1 else index
                    when {
                        index == closer -> {
                            lifecycle.close()
                            null
                        }
                        slot % 3 == 0 -> Outcome.Submitted(submit(coordinator, context))
                        slot % 3 == 1 -> Outcome.Called(
                            core.request {
                                use(context, "a call")
                                yield()
                                use(context, "a call")
                            }
                        )
                        else -> Outcome.Bound(bind(context))
                    }
                }.filterNotNull()
                gate.complete(Unit)

                // Then: every transfer ends, admitted and completed, or failed closed: none is lost
                val results = withContext(Dispatchers.Default) {
                    withTimeout(30.seconds) {
                        outcomes.map { if (it is Outcome.Submitted) it.operation.result() else null }
                    }
                }
                val first = inFlight?.let { upload ->
                    withContext(Dispatchers.Default) { withTimeout(30.seconds) { upload.result() } }
                }
                coordinator.quiesce()
                withClue("round $round") {
                    if (first != null) first.shouldBeAdmitted() shouldBe true
                    outcomes.zip(results).forEach { (outcome, result) ->
                        val took = when (outcome) {
                            is Outcome.Submitted -> result!!.shouldBeAdmitted()
                            is Outcome.Called -> outcome.result.shouldBeAdmitted()
                            is Outcome.Bound -> outcome.took
                        }
                        if (took) admitted++ else refused++
                    }

                    // And: no admitted transfer, call or bind met the SDK clients closed; they closed once, after
                    // the last user went, and the context holds none
                    violations.shouldBeEmpty()
                    context.isClosed shouldBe true
                    context.userCount shouldBe 0
                    root.closes.get() shouldBe 1
                }
            }
        }

        // And: both outcomes occurred, and the scope kept one coordinator and one store, opened once, every
        // machine call on its pump
        admitted shouldBeGreaterThan 0
        refused shouldBeGreaterThan 0
        runtime.registry.all shouldBe listOf(coordinator)
        stores.get() shouldBe 1
        store.log.count { it == "open" } shouldBe 1
        log.offPumpCount shouldBe 0
        runtime.shutdownForTests()
    }

    // What a racer that didn't close did: submitted a transfer, made a call, or tried to bind.
    private sealed interface Outcome {
        class Submitted(val operation: S3Operation<S3UploadResult>) : Outcome

        class Called(val result: Result<Unit, AmplifyS3Exception>) : Outcome

        class Bound(val took: Boolean) : Outcome
    }

    // Submits a test upload with [context], as a transfer API does once its own checks pass.
    private fun submit(
        coordinator: TransferCoordinator,
        context: ServiceContext,
        persists: Boolean = false,
        key: String = "public/test.txt"
    ): S3Operation<S3UploadResult> {
        val machine = TestTransferMachine(log, persists = persists, key = key)
        val handle = TransferHandle<S3UploadResult>(machine.id, EngineHarness.WAITING, coordinator.control, delivery)
        val operation = S3Operation(handle)
        val kind = TransferKind.UPLOAD_FILE.takeIf { persists }
        coordinator.submit(TransferRequest(machine.id, kind, machine, HandleRef.upload(handle), operation, context))
        return operation
    }

    // A rebuilt transfer's bind: if it takes a user, it uses the SDK clients as that user, then gives it back.
    private suspend fun bind(context: ServiceContext): Boolean {
        if (!context.acquireForBind()) return false
        try {
            use(context, "a bind")
            yield()
            use(context, "a bind")
        } finally {
            context.release()
        }
        return true
    }

    // A use of [context]'s SDK clients by a holder of one of its users: one is handed out, and it isn't closed.
    private fun use(context: ServiceContext, by: String) {
        val client = try {
            context.clients.client(context.settings.configuration.region, accelerate = false)
        } catch (e: AmplifyS3ConfigurationException) {
            violations += "$by found the SDK clients closed."
            return
        }
        if ((client as ClosingRoot).closes.get() > 0) violations += "$by used a closed SDK client."
    }

    // True for an admitted outcome, false for one refused with the closed error; any other failure fails the test.
    private fun Result<*, AmplifyS3Exception>.shouldBeAdmitted(): Boolean = when (this) {
        is Result.Success -> true
        is Result.Failure -> {
            withClue(error) { (error is AmplifyS3ConfigurationException && error.message == CLOSED) shouldBe true }
            false
        }
    }

    /** Each round's held upload's gate, which only that upload's request waits at, and the signal that it got there. */
    private class HeldPut {
        @Volatile
        private var gate = CompletableDeferred<Unit>()

        /** Completed once the held upload's request waits at the gate. */
        @Volatile
        var reached = CompletableDeferred<Unit>()
            private set

        fun hold(): CompletableDeferred<Unit> {
            reached = CompletableDeferred()
            return CompletableDeferred<Unit>().also { gate = it }
        }

        suspend fun await() {
            reached.complete(Unit)
            gate.await()
        }

        companion object {
            const val KEY = "public/held.txt"
        }
    }

    /** A transport whose PutObject uses its context's SDK client before and after its request, then succeeds. */
    private inner class UsingTransport(private val context: ServiceContext) : TransferTransport by FakeTransport() {
        override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome {
            use(context, "a transfer")
            if (request.target.key == HeldPut.KEY) held.await()
            use(context, "a transfer")
            return PutOutcome("\"etag\"", null)
        }
    }

    /** A root copy that counts its closes; a lookup for the default region gets it back. */
    private class ClosingRoot(delegate: S3Client = shared) : S3Client by delegate {
        val closes = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
        }

        private companion object {
            // Made once: mocks are slow to make, and a root copy is made each round.
            val shared: S3Client = mockk(relaxed = true)
        }
    }

    // Runs a dispatched close in the call that dispatches it, so it happens the moment the word allows it.
    private object Inline : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    private companion object {
        const val ROUNDS = 200
        const val CLOSED = "This AmplifyS3Client is closed."
        val delivery = TransferDelivery.shared
    }
}
