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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.MultipartFixture.KEY
import com.amplifyframework.storage.s3.client.support.MultipartFixture.MIB
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.MultipartFixture.UPLOAD_ID
import com.amplifyframework.storage.s3.client.support.MultipartFixture.eTag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.id
import com.amplifyframework.storage.s3.client.support.MultipartFixture.identity
import com.amplifyframework.storage.s3.client.support.MultipartFixture.local
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The multipart upload machine on a coordinator as the run gate moves (§5.8, §5.19, spike S6), through the sequences
 * `TransferInterruptionTest` runs PR 18's test machine through: the closed gate holds the parts' stall watchdog, a
 * block that lasts 2 s cuts every part in flight short, and a stall after the gate changed under the parts is an
 * uncounted interruption that sends them again, where one with the gate open throughout fails the upload. A fake
 * transport and virtual time, with a jitter of one half; PR 25 wires the machine into uploadFile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultipartUploadGateTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    private val held = RunGate(GrantState(visible = false, holdAttached = true, epoch = 0), usable)
    private val twenty = S3StallTimeout.Interval(20.seconds)
    private val made = CompleteOutcome("\"etag-object-2\"", null)

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).roundToLong() - currentTime)
        runCurrent()
    }

    // An UploadPart that moves no byte and never answers, unless it is cancelled.
    private fun quiet(): Answer = waitsFor(CompletableDeferred(), returning(eTag(0)))

    // Submits a persisted upload of two parts of 5 MiB to [KEY] in the engine's scope, watched for 20 s.
    private fun EngineHarness.submitUpload(): Submitted {
        val upload = MultipartUpload(
            id = id,
            kind = TransferKind.UPLOAD_FILE,
            path = S3Path.fromString(KEY),
            scope = photos,
            accelerate = false,
            contentType = "video/quicktime",
            metadata = emptyMap(),
            sse = null,
            stallTimeout = twenty,
            source = PartSource.OfFile(local, identity(2 * PART_SIZE)),
            partSize = PART_SIZE
        )
        return submit(MultipartUploadMachine(upload, StallWatchdog.of(twenty)), id, persisted = true)
    }

    // The UploadPart calls so far, oldest first.
    private val EngineHarness.parts: List<FakeTransport.Call>
        get() = transport.calls.filter { it.operation == UPLOAD_PART }

    @Test
    fun `a block a second before a quiet window ends holds the parts' watchdog, so the cut, not a stall, ends them`() =
        engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
            // Given: a background upload of two parts under a hold run, with a 20 s stall timeout, whose UploadParts
            // move no byte, so its watchdog's window, open from 10 s, ends at 20 s
            engine.transport.script(CREATE, returning(UPLOAD_ID))
            engine.transport.script(UPLOAD_PART, quiet(), quiet(), returning(eTag(1)), returning(eTag(2)))
            engine.transport.script(COMPLETE, returning(made))
            val upload = engine.submitUpload()
            runCurrent()
            engine.parts.size shouldBe 2

            // When: at 19 s Data Saver blocks the network, and WorkManager stops the hold run 6 ms later, as on the 34
            // image (spike S6)
            advanceTo(19.0)
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(19.006)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

            // Then: the closed gate held the watchdog, so the window's end at 20 s, which would fail the upload with
            // the stall error and abort it, stalled nothing
            advanceTo(20.999)
            upload.handle.state shouldBe IN_PROGRESS
            engine.parts.map { it.cancelled } shouldBe listOf(false, false)

            // When: the block reaches 2 s
            advanceTo(21.0)

            // Then: the cut stopped both UploadParts, uncounted, and the upload waits for the gate, sending nothing
            // for a minute
            engine.parts.map { it.cancelled } shouldBe listOf(true, true)
            upload.handle.state shouldBe WAITING
            advanceTo(81.0)
            engine.parts.size shouldBe 2

            // When: Data Saver is turned off, and the hold run starts again
            engine.coordinator.network(usable.copy(epoch = 1))
            engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))

            // Then: both parts were sent again, and the Complete completed the upload, with nothing aborted
            upload.operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-object-2\""
            engine.transport.calls.map { it.operation } shouldBe
                listOf(CREATE, UPLOAD_PART, UPLOAD_PART, UPLOAD_PART, UPLOAD_PART, COMPLETE)
        }

    @Test
    fun `a dead connection after a thaw stalls the parts as an uncounted interruption, and they are sent again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload of two parts with a 20 s stall timeout, whose UploadParts each send 1 MiB at 1 s
            engine.transport.script(CREATE, returning(UPLOAD_ID))
            engine.transport.script(UPLOAD_PART, quiet(), quiet(), returning(eTag(1)), returning(eTag(2)))
            engine.transport.script(COMPLETE, returning(made))
            val upload = engine.submitUpload()
            runCurrent()
            val counters = engine.parts.map { checkNotNull(it.counter) }
            advanceTo(1.0)
            counters.forEach { it.add(MIB) }
            runCurrent()

            // When: at 2 s the app goes HOME with no hold run, which closes the gate but, on Android 14, blocks no
            // network, so the parts run on; each sends 1 MiB more behind the closed gate at 5 s, and then the process
            // is frozen until 100 s
            advanceTo(2.0)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTo(5.0)
            counters.forEach { it.add(MIB) }
            advanceTo(100.0)

            // Then: though no byte moved for 95 s, nothing stalled behind the closed gate, which held the watchdog
            engine.parts.map { it.cancelled } shouldBe listOf(false, false)
            upload.handle.state shouldBe IN_PROGRESS

            // When: at the thaw each part pushes 1 MiB more, still below its 5 MiB, into a connection that died
            // meanwhile, and 16 ms later a hold run attaches, which opens the gate; then nothing more moves, as in
            // s6-api34-datasaver-plan's fourth stall
            counters.forEach { it.add(MIB) }
            runCurrent()
            advanceTo(100.016)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            runCurrent()

            // Then: the reopening armed a full interval, so nothing stalls before 120.016 s
            advanceTo(120.015)
            upload.handle.state shouldBe IN_PROGRESS

            // When: that interval passes with the gate open
            advanceTo(120.016)

            // Then: the stall, of parts the gate had closed on, was an uncounted interruption, not the stall error:
            // both UploadParts were cancelled, and the upload waits out each part's uncounted backoff
            engine.parts.map { it.cancelled } shouldBe listOf(true, true)
            upload.handle.state shouldBe WAITING

            // And: once those backoffs' 0.375 s are over, not a counted one's 0.25 s, both parts are sent again and the
            // Complete completes the upload, with nothing aborted
            advanceTo(120.390)
            engine.parts.size shouldBe 2
            advanceTo(120.391)
            engine.parts.size shouldBe 4
            upload.operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-object-2\""
            engine.transport.calls.last().operation shouldBe COMPLETE
        }

    @Test
    fun `the same 20 s with the gate open, and no epoch changed, is a stall that fails the upload and aborts it`() =
        engineTest(gate = { held }) { engine ->
            // Given: the same background upload, under a hold run, whose UploadParts move no byte
            engine.transport.script(CREATE, returning(UPLOAD_ID))
            engine.transport.script(UPLOAD_PART, quiet(), quiet())
            engine.transport.script(ABORT, returning(Unit))
            val upload = engine.submitUpload()
            runCurrent()

            // When: 20 s pass with the gate open and neither epoch changed
            advanceTo(19.999)
            upload.handle.state shouldBe IN_PROGRESS
            advanceTo(20.0)

            // Then: the upload stalled: it stopped both UploadParts and, once they ended, failed with the stall error
            // (§5.19) and aborted the upload
            val error = upload.operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.message shouldBe "The upload made no progress for 20 seconds, so it was stopped."
            upload.handle.state shouldBe FAILED
            engine.parts.map { it.cancelled } shouldBe listOf(true, true)
            runCurrent()
            val abort = engine.transport.calls.last()
            abort.operation shouldBe ABORT
            abort.request.shouldBeInstanceOf<AbortRequest>().uploadId shouldBe UPLOAD_ID
        }
}
