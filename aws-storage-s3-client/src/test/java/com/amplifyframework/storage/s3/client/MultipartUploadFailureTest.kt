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

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.TransportErrors
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.MultipartFixture
import com.amplifyframework.storage.s3.client.support.abort
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.head
import com.amplifyframework.storage.s3.client.support.part
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * How a multipart upload through a client ends when it fails, is cancelled or is paused at the wrong time, on a fake
 * transport and virtual time: one terminal result, its abort once its parts' attempts end (T4, T6, T8) and on a budget
 * of its own (D41), the Complete's retries and what decides it (§5.7), the file checked before each part and the
 * Complete (D47), a cancel or a pause while the run gate holds a request back, and a block's cut of a Complete, which
 * leaves a Create and an abort in flight alone (gate 0c, T8). Swift's MultipartUploadFailureTests ported by name where
 * they port; presigns and copies don't (D41, D47). Robolectric, since a client builds an SDK client.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadFailureTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    // A client on the engine whose threshold is 100 bytes, its transfers through the engine's fake transport.
    private fun EngineHarness.client(configure: AmplifyS3ClientOptions.Builder.() -> Unit = {}) = testClient(
        options = AmplifyS3ClientOptions {
            multipartUploadThreshold = 100
            configure()
        },
        runtime = runtime
    )

    private val EngineHarness.bucketCoordinator: TransferCoordinator
        get() = runtime.registry.coordinator(bucketScope)

    // A sparse file of [size] bytes, which no transport reads.
    private fun file(size: Long, name: String = "video.mov"): File = sparseFile(folder.root, name, size)

    // An answer that waits at [gate] through a stop, as a part S3 already answered goes on, then answers as [then].
    private fun answeredBeforeTheStop(gate: CompletableDeferred<Unit>, then: Answer): Answer = {
        withContext(NonCancellable) { gate.await() }
        then()
    }

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).toLong() - currentTime)
        runCurrent()
    }

    // The gate as the process's grant leaves it, on a usable network.
    private fun grant(visible: Boolean, epoch: Long) = GrantState(visible, holdAttached = false, epoch = epoch)

    // MARK: One terminal result

    @Test
    fun `parts that fail together end the upload once`() = engineTest { engine ->
        // Given: an upload of three parts whose calls run: part 1 to fail with S3's 403 AccessDenied, part 2, which S3
        // answers before any stop, with 400 InvalidArgument, and part 3 to run on
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            waitsFor(first, throwing(s3Failure(403, "AccessDenied"))),
            answeredBeforeTheStop(second, throwing(s3Failure(400, "InvalidArgument"))),
            waitsFor(CompletableDeferred(), partUploaded)
        )
        engine.transport.script(ABORT, aborted)
        val operation = engine.client().uploadFile(path, file(10 * MIB + 1))
        runCurrent()

        // When: parts 1 and 2 fail at once
        first.complete(Unit)
        second.complete(Unit)
        runCurrent()

        // Then: one result, part 1's access denied with S3's status and code (T1), and a failed final snapshot; only
        // part 3's call was cancelled, since part 2's had ended; one abort of mpu-1 (T4)
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>().run {
            statusCode shouldBe 403
            s3ErrorCode shouldBe "AccessDenied"
        }
        operation.state shouldBe S3TransferState.FAILED
        engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(false, false, true)
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
    }

    // MARK: The abort follows the stopped parts (T6)

    @Test
    fun `a cancel aborts once the parts' attempts have ended`() = engineTest { engine ->
        // Given: an upload of three parts whose calls run, part 2's S3 having answered, so it goes on past a stop
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            waitsFor(CompletableDeferred(), partUploaded),
            answeredBeforeTheStop(answered, partUploaded),
            waitsFor(CompletableDeferred(), partUploaded)
        )
        engine.transport.script(ABORT, aborted)
        val operation = engine.client().uploadFile(path, file(10 * MIB + 1))
        runCurrent()

        // When: it is cancelled
        operation.cancel()
        runCurrent()

        // Then: parts 1 and 3 were cancelled at once; no abort was sent, and the upload isn't cancelled yet
        engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(true, false, true)
        engine.transport.abortedUploads.shouldBeEmpty()
        operation.state shouldNotBe S3TransferState.CANCELLED

        // When: part 2 reports its 200
        answered.complete(Unit)

        // Then: the upload ends cancelled, and one abort of mpu-1 goes, of the key in the client's bucket
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>().run {
            message shouldBe "The upload was cancelled."
            recoverySuggestion shouldBe "Start the upload again."
        }
        runCurrent()
        engine.transport.callsOf(ABORT).single().abort.run {
            uploadId shouldBe "mpu-1"
            target shouldBe ObjectTarget(bucketScope, KEY, accelerate = false)
        }
        operation.state shouldBe S3TransferState.CANCELLED
    }

    @Test
    fun `an abort waits at most thirty seconds for a stopped part`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, part 2's going on past a stop and never ending
        val never = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            waitsFor(CompletableDeferred(), partUploaded),
            answeredBeforeTheStop(never, partUploaded)
        )
        engine.transport.script(ABORT, aborted)
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When: it is cancelled at 0 s, and the clock reaches 29 s, then 30 s
        operation.cancel()
        advanceTo(29.0)
        val early = engine.transport.abortedUploads
        val running = operation.state

        advanceTo(30.0)
        val ended = operation.state
        val aborted = engine.transport.abortedUploads

        // Then: no abort was sent, nor the upload cancelled, before 30 s; at 30 s, no later, the stop is taken as
        // ended, the upload ends cancelled and is aborted, though part 2's call still runs
        early.shouldBeEmpty()
        running shouldNotBe S3TransferState.CANCELLED
        ended shouldBe S3TransferState.CANCELLED
        aborted shouldBe listOf("mpu-1")
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        engine.transport.callsOf(UPLOAD_PART)[1].ended shouldBe false
        never.complete(Unit)
    }

    @Test
    fun `a cancel while creating aborts the upload the Create made`() = engineTest { engine ->
        // Given: an upload whose Create is in flight
        val creating = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, waitsFor(creating, created()))
        engine.transport.script(ABORT, aborted)
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When: it is cancelled, then the Create returns mpu-1
        operation.cancel()
        runCurrent()
        val before = engine.transport.abortedUploads
        val state = operation.state
        creating.complete(Unit)

        // Then: nothing was aborted before the Create returned, nor was the upload cancelled; then it ends cancelled,
        // mpu-1 is aborted (T8), and no part was sent
        before.shouldBeEmpty()
        state shouldNotBe S3TransferState.CANCELLED
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        runCurrent()
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
        engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
    }

    // MARK: A cancel while the run gate holds a request back (§5.8, §5.13)

    @Test
    fun `a cancel while the gate holds the Create back ends at once, sending nothing and leaving nothing to abort`() =
        engineTest(gate = { RunGate(grant(visible = false, epoch = 0), usable) }) { engine ->
            // Given: an upload whose Create waits for the closed gate
            val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
            runCurrent()
            val id = TransferId(operation.transferId)
            val parked = engine.bucketCoordinator.snapshot().parked.getValue(id)

            // When: it is cancelled
            operation.cancel()
            val error = operation.result().shouldBeFailure().error
            runCurrent()

            // Then: the Create was withdrawn, unsent, so the upload ended cancelled at once, with no upload to abort
            parked.size shouldBe 1
            error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.bucketCoordinator.snapshot().run {
                this.parked[id].orEmpty().shouldBeEmpty()
                parkedAborts shouldBe 0
            }

            // And: once the gate opens, nothing is sent
            engine.bucketCoordinator.grant(grant(visible = true, epoch = 0))
            runCurrent()
            engine.transport.calls.shouldBeEmpty()
        }

    @Test
    fun `a Complete the gate held at the cancel decides, and its failure cancels and aborts the upload`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload of 101 bytes whose part runs; the gate then closes, and S3 takes the part, so the
            // Complete waits for the gate, and S3 will answer it with a 500
            val part = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, waitsFor(part, partUploaded))
            engine.transport.script(COMPLETE, throwing(s3Failure(500, "InternalError")))
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            val id = TransferId(operation.transferId)
            engine.bucketCoordinator.grant(grant(visible = false, epoch = 1))
            part.complete(Unit)
            runCurrent()
            val waiting = operation.progress.first().state

            // When: it is cancelled
            operation.cancel()
            runCurrent()

            // Then: the Complete, held before the cancel, still waits to decide; nothing is aborted
            waiting shouldBe S3TransferState.WAITING
            engine.bucketCoordinator.snapshot().parked.getValue(id).size shouldBe 1
            engine.transport.callsOf(COMPLETE).shouldBeEmpty()
            operation.state shouldNotBe S3TransferState.CANCELLED

            // When: the gate opens, so the Complete goes and fails with a 500 the policy would retry, and the clock
            // passes that 0.375 s backoff
            engine.bucketCoordinator.grant(grant(visible = true, epoch = 1))
            runCurrent()
            val error = operation.result().shouldBeFailure().error
            advanceTo(1.0)

            // Then: as in Swift, a Complete in flight at a cancel isn't sent again: its failure cancels the upload at
            // once, and mpu-1 is aborted
            error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.transport.callsOf(COMPLETE).size shouldBe 1
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    @Test
    fun `online, a Complete in flight at a cancel that fails cancels and aborts the upload, none sent again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload of 101 bytes whose first Complete is held, then answered with a 500, and whose second
            // S3 would take
            val completing = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(
                COMPLETE,
                waitsFor(completing, throwing(s3Failure(500, "InternalError"))),
                completed("\"etag-mpu\"", "version-2")
            )
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            val inFlight = engine.transport.callsOf(COMPLETE).size

            // When: it is cancelled while the Complete runs, which then fails as the policy would retry, and the clock
            // passes that backoff's end, 0.375 s with a jitter of one half
            operation.cancel()
            runCurrent()
            val deciding = operation.state
            completing.complete(Unit)
            runCurrent()
            advanceTo(1.0)

            // Then: the Complete decided, as Swift's testAPauseOrCancelWhileTheCompleteWaitsToBeSentAgain's in-flight
            // leg does: its failure cancelled the upload with no Complete sent again, and mpu-1's abort cleared, so
            // the taken record went
            inFlight shouldBe 1
            deciding shouldBe S3TransferState.IN_PROGRESS
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            runCurrent()
            engine.transport.callsOf(COMPLETE).size shouldBe 1
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
            engine.store.stored.shouldBeEmpty()
        }

    @Test
    fun `a cancel while the Complete waits to be sent again ends the upload at once and aborts it`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload of 101 bytes whose Complete S3 answers with a 500, so it waits until 0.375 s to be sent
            // again, and would then take
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, throwing(s3Failure(500, "InternalError")), completed())
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            val waiting = operation.state

            // When: it is cancelled at 0.1 s, and the clock passes 0.375 s
            advanceTo(0.1)
            operation.cancel()
            runCurrent()
            val cancelled = operation.state
            advanceTo(1.0)

            // Then: no Complete is in flight, so the cancel ended the upload at once, as Swift's does, and mpu-1 was
            // aborted; no Complete was sent again
            waiting shouldBe S3TransferState.WAITING
            cancelled shouldBe S3TransferState.CANCELLED
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.transport.callsOf(COMPLETE).size shouldBe 1
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    @Test
    fun `a HeadObject a cancelled upload sends while the gate is closed ends unsent, the upload cancelled at once`() =
        engineTest { engine ->
            // Given: an upload of 101 bytes whose Complete is in flight when it is cancelled, and the gate then closes;
            // S3 will answer the Complete with 404 NoSuchUpload
            val completing = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, waitsFor(completing, throwing(s3Failure(404, "NoSuchUpload"))))
            engine.transport.script(HEAD, returning(HeadOutcome(101, "\"etag-mpu\"", EPOCH_MS, "version-9")))
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            val id = TransferId(operation.transferId)
            operation.cancel()
            runCurrent()
            engine.bucketCoordinator.grant(grant(visible = false, epoch = 1))
            runCurrent()

            // When: the Complete's NoSuchUpload comes
            completing.complete(Unit)
            runCurrent()

            // Then: the HeadObject it asks for, sent after the cancel, which the closed gate would hold, ended unsent,
            // so the upload is cancelled at once, nothing parked and nothing to abort, as S3 has no such upload
            operation.state shouldBe S3TransferState.CANCELLED
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.bucketCoordinator.snapshot().run {
                parked[id].orEmpty().shouldBeEmpty()
                parkedAborts shouldBe 0
            }

            // And: once the gate opens, nothing more is sent
            engine.bucketCoordinator.grant(grant(visible = true, epoch = 1))
            runCurrent()
            engine.transport.callsOf(HEAD).shouldBeEmpty()
            engine.transport.callsOf(ABORT).shouldBeEmpty()
        }

    @Test
    fun `a HeadObject the gate held at the cancel still decides once the gate opens`() = engineTest { engine ->
        // Given: an upload of 101 bytes that S3 takes with a hex ETag, whose Complete is held, then answered with 404
        // NoSuchUpload once the gate has closed, so its HeadObject waits for the gate; HeadObject finds the object the
        // part makes, dated a minute after the start
        val completing = CompletableDeferred<Unit>()
        val eTag = "\"${MultipartFixture.multipartETag(listOf(MultipartFixture.hexETag(1)))}\""
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, { MultipartFixture.hexETag((request as PartRequest).partNumber) })
        engine.transport.script(COMPLETE, waitsFor(completing, throwing(s3Failure(404, "NoSuchUpload"))))
        engine.transport.script(HEAD, returning(HeadOutcome(101, eTag, EPOCH_MS + 60_000, "version-9")))
        val operation = engine.client().uploadFile(path, file(101))
        runCurrent()
        val id = TransferId(operation.transferId)
        engine.bucketCoordinator.grant(grant(visible = false, epoch = 1))
        completing.complete(Unit)
        runCurrent()
        val parked = engine.bucketCoordinator.snapshot().parked.getValue(id).size

        // When: it is cancelled, then the gate opens
        operation.cancel()
        runCurrent()
        val held = engine.bucketCoordinator.snapshot().parked.getValue(id).size
        engine.bucketCoordinator.grant(grant(visible = true, epoch = 1))
        runCurrent()

        // Then: the cancel left the HeadObject waiting, as it decides (§5.13); sent once the gate opened, it found the
        // upload's object, which completes the upload, and nothing was aborted, as S3 has no such upload
        parked shouldBe 1
        held shouldBe 1
        engine.transport.callsOf(HEAD).size shouldBe 1
        operation.state shouldBe S3TransferState.COMPLETED
        operation.result().shouldBeSuccess().data.item.run {
            this.eTag shouldBe eTag
            versionId shouldBe "version-9"
        }
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    @Test
    fun `a pause and a resume while the gate holds the Create back leave it waiting for the gate`() =
        engineTest(gate = { RunGate(grant(visible = false, epoch = 0), usable) }) { engine ->
            // Given: an upload of 101 bytes whose Create waits for the closed gate
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            val id = TransferId(operation.transferId)

            // When: it is paused and resumed, and 10 s pass with the gate still closed
            operation.pause()
            runCurrent()
            operation.resume()
            runCurrent()
            advanceTo(10.0)

            // Then: only a cancel withdraws a Create (§5.8): it still waits, and nothing was sent
            engine.bucketCoordinator.snapshot().parked.getValue(id).size shouldBe 1
            engine.transport.calls.shouldBeEmpty()

            // And: once the gate opens, the upload completes
            engine.bucketCoordinator.grant(grant(visible = true, epoch = 0))
            operation.result().shouldBeSuccess()
        }

    @Test
    fun `a paused and resumed upload whose Complete comes due behind a closed gate waits for the gate`() =
        engineTest { engine ->
            // Given: an upload of 101 bytes whose part's first attempt runs until stopped, and whose second waits to be
            // let go
            val release = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(
                UPLOAD_PART,
                waitsFor(CompletableDeferred(), partUploaded),
                waitsFor(release, partUploaded)
            )
            engine.transport.script(COMPLETE, completed())
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()

            // When: it is paused and resumed with the gate open; the gate then closes, S3 takes the part, and 200 s
            // pass
            operation.pause()
            runCurrent()
            operation.resume()
            runCurrent()
            engine.bucketCoordinator.grant(grant(visible = false, epoch = 1))
            runCurrent()
            release.complete(Unit)
            runCurrent()
            advanceTo(200.0)

            // Then: a pause doesn't mark the transfer cancelled, so its Complete waits for the gate rather than ending
            // unsent, the upload waiting; once the gate opens, it completes
            operation.state shouldBe S3TransferState.WAITING
            engine.transport.callsOf(COMPLETE).shouldBeEmpty()
            engine.bucketCoordinator.grant(grant(visible = true, epoch = 1))
            operation.result().shouldBeSuccess()
            engine.transport.callsOf(COMPLETE).size shouldBe 1
        }

    @Test
    fun `a block doesn't cut a Create in flight, so the parts go to the upload its late 200 names`() =
        engineTest { engine ->
            // Given: an upload of 101 bytes whose Create is in flight when Data Saver blocks the network at 1 s; S3
            // made mpu-1, its 200 held behind the block
            val held = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, waitsFor(held, created()))
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            advanceTo(1.0)
            engine.bucketCoordinator.network(usable.copy(blocked = true, epoch = 1))

            // When: the block lasts a minute, then ends, and the 200 arrives
            advanceTo(61.0)
            val blocked = operation.state
            engine.bucketCoordinator.network(usable.copy(epoch = 1))
            held.complete(Unit)

            // Then: the cut left the Create running, the upload waiting meanwhile; mpu-1 took the part and the
            // Complete, with one Create sent and nothing aborted, where a Create sent again would leave mpu-1 behind
            operation.result().shouldBeSuccess()
            blocked shouldBe S3TransferState.WAITING
            engine.transport.callsOf(CREATE).single().cancelled shouldBe false
            engine.transport.callsOf(UPLOAD_PART).single().part.uploadId shouldBe "mpu-1"
            engine.transport.callsOf(COMPLETE).single().complete.uploadId shouldBe "mpu-1"
            engine.transport.callsOf(ABORT).shouldBeEmpty()
        }

    @Test
    fun `a block doesn't cut a Create in flight, so a cancel during the block aborts the upload its late 200 names`() =
        engineTest { engine ->
            // Given: an upload whose Create is in flight when Data Saver blocks the network at 1 s; S3 made mpu-1, its
            // 200 held behind the block
            val held = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, waitsFor(held, created()))
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
            runCurrent()
            advanceTo(1.0)
            engine.bucketCoordinator.network(usable.copy(blocked = true, epoch = 1))

            // When: the block reaches 2 s, and the upload is cancelled at 4 s
            advanceTo(3.0)
            val atTheCut = operation.state
            advanceTo(4.0)
            operation.cancel()
            runCurrent()

            // Then: the cut left the Create running, nothing parked, the upload waiting; the cancel waits for the
            // Create's answer (T8)
            engine.transport.callsOf(CREATE).single().cancelled shouldBe false
            atTheCut shouldBe S3TransferState.WAITING
            engine.bucketCoordinator.snapshot().parked[TransferId(operation.transferId)].orEmpty().shouldBeEmpty()
            operation.state shouldNotBe S3TransferState.CANCELLED

            // When: the block ends, and the 200 arrives
            engine.bucketCoordinator.network(usable.copy(epoch = 1))
            held.complete(Unit)

            // Then: the upload ends cancelled, and the abort of mpu-1 goes and clears, so the taken record goes; one
            // Create was sent, and no part
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            runCurrent()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
            engine.transport.callsOf(CREATE).size shouldBe 1
            engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
            engine.store.stored.shouldBeEmpty()
        }

    @Test
    fun `a Complete the block cut after a cancel goes no further, and the upload ends cancelled, its abort waiting`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload of 101 bytes whose Complete is in flight when it is cancelled, so the Complete decides
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, waitsFor(CompletableDeferred(), completed()))
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()
            operation.cancel()
            runCurrent()
            val deciding = operation.state

            // When: Data Saver blocks the network at 1 s, and the block reaches 2 s
            advanceTo(1.0)
            engine.bucketCoordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(3.0)

            // Then: the cut stopped the Complete, uncounted, which after the cancel ends the upload cancelled, with no
            // Complete sent again, as Swift's does at any failure but NoSuchUpload; its record keeps mpu-1, marked
            // delivered once taken, while the abort waits for the gate
            deciding shouldBe S3TransferState.IN_PROGRESS
            engine.transport.callsOf(COMPLETE).single().cancelled shouldBe true
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            runCurrent()
            engine.bucketCoordinator.snapshot().parkedAborts shouldBe 1
            engine.store.stored.single().record.run {
                uploadId shouldBe "mpu-1"
                delivered shouldBe true
            }

            // When: the block ends
            engine.bucketCoordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: the abort went once and cleared, so the taken record went (Swift's closeRecord); no Complete was
            // sent again
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
            engine.transport.callsOf(COMPLETE).size shouldBe 1
            engine.store.stored.shouldBeEmpty()
        }

    // MARK: The abort's own budget (§5.6, D41)

    @Test
    fun `a failed abort warns with its upload ID`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: an upload whose part S3 refuses with 403, and whose abort S3 answers with 503 SlowDown each time, as
        // Swift's test does: a failure a later try may get past
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
        engine.transport.script(ABORT, *Array(8) { throwing(s3Failure(503, "SlowDown")) })

        // When: it fails, and a minute passes
        engine.client().uploadFile(path, file(101)).result().shouldBeFailure()
        advanceTo(60.0)

        // Then: throttling's 1 + 7 aborts went (§5.7); the one line logged above debug is the warning, which names the
        // upload ID, neither a key nor a path, and says a later launch aborts the upload, if its record was saved, for
        // at most 7 days, or the lifecycle rule removes the parts; no failure reaches a log (D25)
        engine.transport.callsOf(ABORT).size shouldBe 8
        engine.logger.messages.filter { (level, _) -> level >= LogLevel.Info }.map { it.second } shouldBe listOf(
            "Transfer coordinator ${engine.bucketCoordinator.hash16} could not abort multipart upload mpu-1, whose " +
                "parts S3 keeps until a later launch aborts it, if its record was saved, for at most 7 days, or the " +
                "bucket's lifecycle rule removes them."
        )
        engine.logger.causes.filterNotNull().shouldBeEmpty()
    }

    @Test
    fun `an abort S3 refuses warns once that the credentials need the permission to abort`() = engineTest { engine ->
        // Given: an upload whose part S3 refuses with 403, and whose abort S3 refuses with 403 AccessDenied, as without
        // s3:AbortMultipartUpload, its message naming the principal, the account and the key, as a same-account
        // AccessDenied does
        val refusal = "User: arn:aws:sts::123456789012:assumed-role/authRole/CognitoIdentityCredentials is not " +
            "authorized to perform: s3:AbortMultipartUpload on resource: \"arn:aws:s3:::my-app-bucket/$KEY\""
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
        engine.transport.script(ABORT, throwing(s3Failure(403, "AccessDenied", refusal)))

        // When: it fails, its result taken, and a minute passes
        engine.client().uploadFile(path, file(101)).result().shouldBeFailure()
        advanceTo(60.0)

        // Then: a refusal is permanent, so the abort went once (§5.7); the one line logged above debug is Swift's
        // refusal warning, which names the upload ID, neither a key nor a path, and the permission the credentials
        // need; neither S3's message nor the failure reaches a log (D25); and, as it says, no record keeps the upload
        engine.transport.callsOf(ABORT).size shouldBe 1
        engine.logger.messages.filter { (level, _) -> level >= LogLevel.Info }.map { it.second } shouldBe listOf(
            "Transfer coordinator ${engine.bucketCoordinator.hash16} was refused the abort of multipart upload " +
                "mpu-1 (AccessDenied): the credentials need s3:AbortMultipartUpload. No record keeps the upload; its " +
                "parts stay until the bucket's lifecycle rule removes them."
        )
        engine.logger.causes.filterNotNull().shouldBeEmpty()
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `an abort that fails for a reason that may pass is sent again, its upload ID held meanwhile`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload whose part S3 refuses with 403, and whose abort S3 answers with 500 InternalError,
            // then drops, then takes
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
            engine.transport.script(
                ABORT,
                throwing(s3Failure(500, "InternalError")),
                throwing(droppedConnection()),
                aborted
            )

            // When: it fails, and the clock passes 0.25 s and 0.75 s, the ends of the transient tier's backoffs with a
            // jitter of one half
            engine.client().uploadFile(path, file(101)).result().shouldBeFailure()
            runCurrent()
            val sent = mutableListOf(engine.transport.callsOf(ABORT).size)
            val held = engine.bucketCoordinator.snapshot().abortsInFlight
            listOf(0.249, 0.25, 0.749, 0.75).forEach { seconds ->
                advanceTo(seconds)
                sent += engine.transport.callsOf(ABORT).size
            }

            // Then: the abort of mpu-1 went at 0, 0.25 and 0.75 s, its upload ID held between, so no other abort of
            // it could start (T4); the third cleared it, and nothing warned
            sent shouldBe listOf(1, 1, 2, 2, 3)
            held shouldBe setOf("mpu-1")
            engine.transport.abortedUploads shouldBe List(3) { "mpu-1" }
            engine.bucketCoordinator.snapshot().abortsInFlight.shouldBeEmpty()
            engine.logger.messages.none { (level, _) -> level == LogLevel.Warn } shouldBe true
        }

    @Test
    fun `an abort that keeps failing is sent four times, then warns once and leaves its upload ID for cleanup`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload whose part S3 refuses with 403, and whose abort S3 answers with 500 InternalError each
            // time, at times the test records
            val times = mutableListOf<Long>()
            val failing: Answer = {
                times += testScheduler.currentTime
                throw s3Failure(500, "InternalError")
            }
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
            engine.transport.script(ABORT, *Array(4) { failing })

            // When: it fails, and a minute passes
            engine.client().uploadFile(path, file(101)).result().shouldBeFailure()
            advanceTo(60.0)

            // Then: 1 + 3 aborts, the transient tier's, at 0, 0.25, 0.75 and 1.75 s with a jitter of one half; then
            // one warning, and the record keeps mpu-1 for startup cleanup, marked delivered
            times shouldBe listOf(0L, 250L, 750L, 1_750L)
            engine.logger.messages.count { (level, message) -> level == LogLevel.Warn && "mpu-1" in message } shouldBe 1
            engine.store.stored.single().record.run {
                uploadId shouldBe "mpu-1"
                delivered shouldBe true
            }
        }

    @Test
    fun `an abort waiting to go again keeps its time when another upload's deadline wakes the coordinator first`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: upload A, whose part S3 refuses with 403 and whose abort S3 answers with 500 twice, then takes;
            // and upload B, of one part, whose Complete gets no response once, so it is sent again at 0.375 s
            engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
            engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")), partUploaded)
            engine.transport.script(ABORT, *Array(2) { throwing(s3Failure(500, "InternalError")) }, aborted)
            engine.transport.script(COMPLETE, throwing(droppedConnection()), completed())
            val first = engine.client().uploadFile(S3Path.fromString("public/a.mov"), file(101, "a.mov"))
            runCurrent()
            val second = engine.client().uploadFile(S3Path.fromString("public/b.mov"), file(101, "b.mov"))
            runCurrent()

            // When: the clock reaches 0.25 s, when A's abort goes again and fails, to go again at 0.75 s; then 0.375 s,
            // when B's Complete wakes the coordinator first; then 0.75 s
            advanceTo(0.25)
            advanceTo(0.375)
            val secondState = second.state
            advanceTo(0.75)

            // Then: B completed at 0.375 s, and A's third abort still went at 0.75 s, and cleared
            first.result().shouldBeFailure()
            secondState shouldBe S3TransferState.COMPLETED
            engine.transport.abortedUploads shouldBe List(3) { "mpu-a" }
            engine.bucketCoordinator.snapshot().abortsInFlight.shouldBeEmpty()
        }

    @Test
    fun `a block doesn't cut an abort in flight, and one that then gets no response waits for the gate, uncounted`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload whose part S3 refuses with 403, so it fails and is aborted; the abort's connection
            // drops once the test lets it, and S3 takes the next abort
            val drops = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, throwing(s3Failure(403, "AccessDenied")))
            engine.transport.script(ABORT, waitsFor(drops, throwing(droppedConnection())), aborted)
            engine.client().uploadFile(path, file(101)).result().shouldBeFailure()
            runCurrent()

            // When: Data Saver blocks the network at 1 s, for an hour
            advanceTo(1.0)
            engine.bucketCoordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(3_601.0)

            // Then: the cut stops only a transfer's attempts, so the abort runs on, uncancelled (PR 18); its upload ID
            // is held (T4), and the taken record keeps it
            engine.transport.callsOf(ABORT).single().cancelled shouldBe false
            engine.bucketCoordinator.snapshot().abortsInFlight shouldBe setOf("mpu-1")
            engine.store.stored.single().record.uploadId shouldBe "mpu-1"

            // When: its connection then drops, and the clock passes 0.25 s, a counted failure's backoff at a jitter of
            // one half, and 0.375 s, an uncounted one's
            drops.complete(Unit)
            advanceTo(3_601.374)
            val backingOff = engine.bucketCoordinator.snapshot().parkedAborts
            advanceTo(3_601.375)

            // Then: it ran under a gate that changed since it was sent, so its failure counts for nothing (G2): its
            // backoff over, the abort waits for the gate, sent once, its upload ID still held
            backingOff shouldBe 0
            engine.transport.callsOf(ABORT).size shouldBe 1
            engine.bucketCoordinator.snapshot().run {
                parkedAborts shouldBe 1
                abortsInFlight shouldBe setOf("mpu-1")
            }

            // When: the block ends
            engine.bucketCoordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: the abort went again and cleared, and the record went; nothing warned
            engine.transport.abortedUploads shouldBe listOf("mpu-1", "mpu-1")
            engine.bucketCoordinator.snapshot().abortsInFlight.shouldBeEmpty()
            engine.store.stored.shouldBeEmpty()
            engine.logger.messages.none { (level, _) -> level == LogLevel.Warn } shouldBe true
        }

    // MARK: Pause and the Complete (T7)

    @Test
    fun `a pause while completing is a no-op`() = engineTest { engine ->
        // Given: an upload of two parts whose Complete is held
        val completing = CompletableDeferred<Unit>()
        val size = 5 * MIB + 1
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, waitsFor(completing, completed("\"etag-mpu\"")))
        val operation = engine.client().uploadFile(path, file(size))
        runCurrent()

        // When: it is paused while the Complete runs, which then returns
        operation.pause()
        runCurrent()
        val paused = operation.progress.first()
        completing.complete(Unit)

        // Then: it still showed every byte in progress, sent no other request, and completed with the Complete's ETag
        paused shouldBe S3TransferProgress(size, size, S3TransferState.IN_PROGRESS)
        operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        engine.transport.callsOf(UPLOAD_PART).size shouldBe 2
    }

    @Test
    fun `a paused part that finished first keeps its ETag`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, part 2's S3 having answered, so it goes on past the stop
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            waitsFor(CompletableDeferred(), partUploaded),
            answeredBeforeTheStop(answered, partUploaded),
            partUploaded
        )
        engine.transport.script(COMPLETE, completed())
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When: it is paused, part 2 then reports its 200, and it is resumed
        operation.pause()
        runCurrent()
        val state = operation.state
        answered.complete(Unit)
        runCurrent()
        operation.resume()
        operation.result().shouldBeSuccess()

        // Then: it showed paused; the resume sent only part 1 again; the Complete names part 2 with its first ETag
        state shouldBe S3TransferState.PAUSED
        engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber } shouldBe listOf(1, 2, 1)
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.number to it.eTag } shouldBe
            listOf(1 to "\"etag-1\"", 2 to "\"etag-2\"")
    }

    // MARK: The Create, the Complete and what decides it (§5.7)

    @Test
    fun `a failed Create fails the upload without an abort`() = engineTest { engine ->
        // Given: a client whose Create S3 refuses with 403 AccessDenied
        engine.transport.script(CREATE, throwing(s3Failure(403, "AccessDenied")))

        // When
        val error = engine.client().uploadFile(path, file(5 * MIB + 1)).result().shouldBeFailure().error
        runCurrent()

        // Then: access denied with S3's status; no part was sent and nothing aborted
        error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>().statusCode shouldBe 403
        engine.transport.calls.map { it.operation } shouldBe listOf(CREATE)
    }

    @Test
    fun `a failed Complete is listed once, then aborts the upload`() = engineTest { engine ->
        // Given: an upload of two parts whose Complete S3 answers with 400 InvalidPart, though ListParts finds both
        // parts at their sizes with their ETags
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, *Array(2) { throwing(s3Failure(400, "InvalidPart")) })
        engine.transport.script(
            LIST_PARTS,
            returning(
                PartsPage(
                    listOf(ListedPart(1, 5 * MIB, "\"etag-1\""), ListedPart(2, 1, "\"etag-2\"")),
                    nextMarker = null
                )
            )
        )
        engine.transport.script(ABORT, aborted)

        // When
        val error = engine.client().uploadFile(path, file(5 * MIB + 1)).result().shouldBeFailure().error
        runCurrent()

        // Then: ListParts repaired it once, so the Complete went twice (D42); then the upload failed with the service
        // error, S3's 400 and InvalidPart, and was aborted, as Swift fails every InvalidPart
        error.shouldBeInstanceOf<AmplifyS3ServiceException>().run {
            message shouldBe "A part of the multipart upload isn't one S3 holds. S3 returned HTTP 400 InvalidPart."
            statusCode shouldBe 400
            s3ErrorCode shouldBe "InvalidPart"
        }
        engine.transport.calls.map { it.operation } shouldBe
            listOf(CREATE, UPLOAD_PART, UPLOAD_PART, COMPLETE, LIST_PARTS, COMPLETE, ABORT)
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
    }

    @Test
    fun `a Complete that fails for a network drop is sent again`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: an upload of two parts whose Complete gets no response twice, then succeeds, with a jitter of one half
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, throwing(droppedConnection()), throwing(droppedConnection()), completed())
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When / Then: the Complete is sent again at 0.375 s, the upload waiting meanwhile, and again at 1.125 s, its
        // own count's equal-jitter backoffs
        advanceTo(0.374)
        engine.transport.callsOf(COMPLETE).size shouldBe 1
        advanceTo(0.375)
        engine.transport.callsOf(COMPLETE).size shouldBe 2
        operation.state shouldBe S3TransferState.WAITING
        advanceTo(1.124)
        engine.transport.callsOf(COMPLETE).size shouldBe 2
        advanceTo(1.125)
        engine.transport.callsOf(COMPLETE).size shouldBe 3

        // And: the third completes it, with no abort
        operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    @Test
    fun `a Complete whose 200 names no object is sent again`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: an upload of two parts whose Complete's 200 twice names no object, as the transport reads a missing or
        // empty ETag (Swift's 107f92dfc), then names it
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(
            COMPLETE,
            *Array(2) { throwing(TransportErrors.completedWithoutETag()) },
            completed("\"etag-mpu\"", "version-3")
        )
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When
        advanceTo(0.375)
        val sent = engine.transport.callsOf(COMPLETE).size
        val state = operation.state
        advanceTo(1.125)

        // Then: sent again at 0.375 s and at 1.125 s, waiting meanwhile; the third's ETag and version ID, no abort
        sent shouldBe 2
        state shouldBe S3TransferState.WAITING
        operation.result().shouldBeSuccess().data.item.run {
            eTag shouldBe "\"etag-mpu\""
            versionId shouldBe "version-3"
        }
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    @Test
    fun `a NoSuchUpload Complete completes with the object HeadObject finds`() = engineTest { engine ->
        // Given: an upload of two parts that S3 takes with hex ETags, whose Complete S3 answers with 404 NoSuchUpload,
        // and whose HeadObject finds an object of the file's size, with the parts' multipart ETag, dated a minute after
        // the upload started
        val size = 5 * MIB + 1
        val eTag = "\"${MultipartFixture.multipartETag(listOf(1, 2).map(MultipartFixture::hexETag))}\""
        scriptNoSuchUploadComplete(engine)
        engine.transport.script(HEAD, returning(HeadOutcome(size, eTag, EPOCH_MS + 60_000, "version-9")))

        // When
        val item = engine.client().uploadFile(path, file(size)).result().shouldBeSuccess().data.item
        runCurrent()

        // Then: HeadObject asked about the key in the client's bucket; the value has that object's ETag and version
        // ID and the file's size; nothing was aborted, as S3 has no such upload
        engine.transport.callsOf(HEAD).single().head shouldBe HeadRequest(ObjectTarget(bucketScope, KEY, false))
        item.eTag shouldBe eTag
        item.versionId shouldBe "version-9"
        item.size shouldBe size
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    @Test
    fun `a NoSuchUpload Complete fails when HeadObject finds another object`() = engineTest { engine ->
        // Given: as above, but HeadObject finds an object of the file's size, dated after the start, whose ETag is
        // another upload's of two parts
        val size = 5 * MIB + 1
        scriptNoSuchUploadComplete(engine)
        engine.transport.script(
            HEAD,
            returning(HeadOutcome(size, "\"5d41402abc4b2a76b9719d911017c592-2\"", EPOCH_MS + 60_000, "version-9"))
        )

        // When
        val error = engine.client().uploadFile(path, file(size)).result().shouldBeFailure().error
        runCurrent()

        // Then: not found, with S3's 404 and NoSuchUpload; nothing was aborted
        error.shouldBeInstanceOf<AmplifyS3NotFoundException>().run {
            statusCode shouldBe 404
            s3ErrorCode shouldBe "NoSuchUpload"
        }
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    // MARK: The path, a part's failures and the stall watchdog

    @Test
    fun `an identity path without a provider fails before the Create`() = engineTest { engine ->
        // Given: a client with no identity ID provider, and a file over the threshold
        val local = file(5 * MIB + 1)

        // When
        val error = engine.client().uploadFile(S3Path.fromIdentityId { "private/$it/video.mov" }, local).result()
            .shouldBeFailure().error

        // Then: configuration, as any request with such a path; nothing was sent
        error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `a part whose credentials provider fails ends the upload and aborts it`() = engineTest { engine ->
        // Given: an upload of two parts whose first part's call fails as one whose credentials provider threw does:
        // the effect's recorder has the provider's failure (D6)
        val failure = IllegalStateException("No credentials.")
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            {
                currentCoroutineContext()[CredentialsRecorder]?.lastFailure = failure
                throw failure
            },
            waitsFor(CompletableDeferred(), partUploaded)
        )
        engine.transport.script(ABORT, aborted)

        // When
        val error = engine.client().uploadFile(path, file(5 * MIB + 1)).result().shouldBeFailure().error
        runCurrent()

        // Then: credentials, with the provider's own throwable as its cause; mpu-1 is aborted
        error.shouldBeInstanceOf<AmplifyS3CredentialsException>().cause shouldBeSameInstanceAs failure
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
    }

    @Test
    fun `a part the system cancelled is retried`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: an upload of two parts whose part 1 ends with a cancellation the coordinator didn't cause
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            throwing(CancellationException("Cancelled from outside.")),
            partUploaded,
            partUploaded
        )
        engine.transport.script(COMPLETE, completed())
        val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
        runCurrent()
        val first = engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber }

        // When: the clock reaches its backoff's end, a transient failure's, 0.25 s with a jitter of one half
        advanceTo(0.25)

        // Then: part 1 goes again, and the upload completes with both parts
        first shouldBe listOf(1, 2)
        operation.result().shouldBeSuccess()
        engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber } shouldBe listOf(1, 2, 1)
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.number } shouldBe listOf(1, 2)
    }

    @Test
    fun `a part that makes no progress for the stall timeout ends the upload and aborts it`() = engineTest { engine ->
        // Given: a client with a 20 s stall timeout, and an upload of 101 bytes whose part never answers
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, waitsFor(CompletableDeferred(), partUploaded))
        engine.transport.script(ABORT, aborted)
        val client = engine.client { progressStallTimeout = S3StallTimeout.Interval(20.seconds) }
        val operation = client.uploadFile(path, file(101))
        runCurrent()

        // When
        advanceTo(19.0)
        val running = operation.state
        advanceTo(20.0)
        val stalled = operation.state
        val aborted = engine.transport.abortedUploads

        // Then: still running at 19 s; at 20 s, no later, it stalls with the transfer error, its part cancelled and
        // mpu-1 aborted (§5.19)
        running shouldBe S3TransferState.IN_PROGRESS
        stalled shouldBe S3TransferState.FAILED
        aborted shouldBe listOf("mpu-1")
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>().message shouldBe
            "The upload made no progress for 20 seconds, so it was stopped."
        engine.transport.callsOf(UPLOAD_PART).single().cancelled shouldBe true
    }

    @Test
    fun `a watchdog deadline that passes while completing does nothing`() = engineTest { engine ->
        // Given: a client with a 60 s stall timeout, and an upload of two parts whose Complete is held
        val completing = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, waitsFor(completing, completed("\"etag-mpu\"")))
        val client = engine.client { progressStallTimeout = S3StallTimeout.Interval(60.seconds) }
        val operation = client.uploadFile(path, file(5 * MIB + 1))
        runCurrent()

        // When: the clock passes the watchdog's old deadlines, then the Complete returns
        advanceTo(120.0)
        val state = operation.state
        completing.complete(Unit)

        // Then: the upload neither stalled nor was aborted, and completes with the Complete's result
        state shouldBe S3TransferState.IN_PROGRESS
        operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
        engine.transport.callsOf(ABORT).shouldBeEmpty()
    }

    // MARK: The file (D47)

    @Test
    fun `a file that changes before its first part fails the upload, and the upload is aborted`() =
        engineTest { engine ->
            // Given: an upload of a file of 5 MiB and a byte whose Create is in flight
            val creating = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, waitsFor(creating, created()))
            engine.transport.script(ABORT, aborted)
            val local = file(5 * MIB + 1)
            val operation = engine.client().uploadFile(path, local)
            runCurrent()

            // When: the file is replaced with one of 10 bytes, and the Create returns
            local.writeBytes(ByteArray(10))
            creating.complete(Unit)

            // Then: the file is inspected before the first part, so it fails with localFile; no part was sent, and
            // mpu-1 is aborted, so the object never mixes two versions of the file
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>().run {
                message shouldBe "The file to upload changed after the upload started."
                recoverySuggestion shouldBe "Start the upload again once nothing is writing to the file."
            }
            runCurrent()
            engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    @Test
    fun `a file that changes while a part is sent fails before the next part, and the upload is aborted`() =
        engineTest { engine ->
            // Given: an upload of two parts of a file whose first part's call rewrites the file, as an app writing to
            // it would, before S3 takes the part
            val local = File(folder.root, "video.mov").apply { writeBytes(ByteArray((5 * MIB + 1).toInt())) }
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, {
                local.writeBytes(ByteArray((5 * MIB + 1).toInt()) { 7 })
                local.setLastModified(local.lastModified() + 10_000)
                "\"etag-1\""
            })
            engine.transport.script(ABORT, aborted)

            // When
            val error = engine.client().uploadFile(path, local).result().shouldBeFailure().error
            runCurrent()

            // Then: the inspection before part 2 finds the change, so the upload fails with localFile before part 2
            // is sent, and mpu-1 is aborted
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The file to upload changed after the upload started."
            engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber } shouldBe listOf(1)
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    @Test
    fun `a file that changes while its last part is sent fails before the Complete, and the upload is aborted`() =
        engineTest { engine ->
            // Given: an upload of two parts of a file whose last part's call rewrites the file, after that part's
            // check, as an app writing to it would, before S3 takes the part
            val size = (5 * MIB + 1).toInt()
            val local = File(folder.root, "video.mov").apply { writeBytes(ByteArray(size)) }
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded, {
                local.writeBytes(ByteArray(size) { 7 })
                local.setLastModified(local.lastModified() + 10_000)
                "\"etag-2\""
            })
            engine.transport.script(COMPLETE, completed())
            engine.transport.script(ABORT, aborted)

            // When
            val error = engine.client().uploadFile(path, local).result().shouldBeFailure().error
            runCurrent()

            // Then: the inspection once S3 holds every part finds the change, so the upload fails with localFile, no
            // Complete joins two versions of the file, and mpu-1 is aborted (D47)
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The file to upload changed after the upload started."
            engine.transport.callsOf(UPLOAD_PART).map { it.part.partNumber } shouldBe listOf(1, 2)
            engine.transport.callsOf(COMPLETE).shouldBeEmpty()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    @Test
    fun `a file deleted before a part fails with localFile, and the upload is aborted`() = engineTest { engine ->
        // Given: an upload whose Create is in flight
        val creating = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, waitsFor(creating, created()))
        engine.transport.script(ABORT, aborted)
        val local = file(5 * MIB + 1)
        val operation = engine.client().uploadFile(path, local)
        runCurrent()

        // When: the file is deleted, and the Create returns
        local.delete()
        creating.complete(Unit)

        // Then: the inspection before part 1 fails with its own error; no part was sent, and mpu-1 is aborted
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
            "The file to upload is missing."
        runCurrent()
        engine.transport.callsOf(UPLOAD_PART).shouldBeEmpty()
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
    }

    // Scripts a Create, two parts that S3 takes with hex ETags, and a Complete that S3 answers with NoSuchUpload.
    private fun scriptNoSuchUploadComplete(engine: EngineHarness) {
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            *Array<Answer>(2) { { MultipartFixture.hexETag((request as PartRequest).partNumber) } }
        )
        engine.transport.script(COMPLETE, throwing(s3Failure(404, "NoSuchUpload")))
    }

    private companion object {
        const val KEY = "public/video.mov"
        const val MIB = 1_024L * 1_024
    }
}
