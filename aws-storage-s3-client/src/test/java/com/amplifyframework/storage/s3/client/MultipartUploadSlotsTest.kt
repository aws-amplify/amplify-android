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
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.PartGates
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.partsMade
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Multipart uploads through a client in the scope's one cap of four data-request slots (D45): how their parts share the
 * slots with each other and with a downloadData, a pause that frees its slots at once (MC 23), the stops a paused
 * upload takes as ended at 30 s, which the coordinator then forgets (T6), those of parts a block cut short too, and a
 * gate that closes, which leaves the parts in flight running (§5.8 rule 2). Swift's PartSlotTests ported by name where
 * they port, with the real machine, which inspects the file before each part's want (D47). Robolectric, since a client
 * builds an SDK client.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadSlotsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    private fun EngineHarness.client() =
        testClient(options = AmplifyS3ClientOptions { multipartUploadThreshold = 100 }, runtime = runtime)

    private val EngineHarness.bucketCoordinator: TransferCoordinator
        get() = runtime.registry.coordinator(bucketScope)

    // An upload of [parts] parts of 5 MiB, the last a byte, to public/<name>, from a sparse file.
    private fun EngineHarness.upload(name: String, parts: Int): S3Operation<S3UploadResult> {
        val size = (parts - 1) * PART_SIZE + 1
        return client().uploadFile(S3Path.fromString("public/$name"), sparseFile(folder.root, name, size))
    }

    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).toLong() - currentTime)
        runCurrent()
    }

    @Test
    fun `one cap holds across two uploads and the slots even out`() = engineTest { engine ->
        // Given: an upload A of six parts, whose parts 1 to 4 run, then an upload B of three parts to the same bucket
        val gates = PartGates()
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(9) { gates.answer })
        engine.transport.script(COMPLETE, completed(), completed())
        val first = engine.upload("a.mov", 6)
        runCurrent()
        val second = engine.upload("b.mov", 3)
        runCurrent()
        partsMade(engine.transport) shouldContainExactlyInAnyOrder (1..4).map { A to it }
        engine.bucketCoordinator.snapshot().slotsInUse shouldBe 4

        // When / Then: A's parts 1 to 4 complete in turn, then B's part 1; each freed slot goes to the upload holding
        // fewest, so B's parts 1 and 2 start, then A's 5 and 6, once A holds fewer, then B's 3; four run after each
        val steps = listOf(
            (A to 1) to (B to 1),
            (A to 2) to (B to 2),
            (A to 3) to (A to 5),
            (A to 4) to (A to 6),
            (B to 1) to (B to 3)
        )
        steps.forEach { (done, next) ->
            withClue("after $done") {
                gates.upload(done.first, done.second)
                runCurrent()
                partsMade(engine.transport).last() shouldBe next
                engine.bucketCoordinator.snapshot().slotsInUse shouldBe 4
            }
        }

        // And: the rest upload, and both complete, with nine parts sent
        listOf(A to 5, A to 6, B to 2, B to 3).forEach { gates.upload(it.first, it.second) }
        first.result().shouldBeSuccess()
        second.result().shouldBeSuccess()
        partsMade(engine.transport).size shouldBe 9
        engine.bucketCoordinator.snapshot().slotsInUse shouldBe 0
    }

    @Test
    fun `between uploads holding as few slots the earliest submitted gets the slot`() = engineTest { engine ->
        // Given: an upload A of six parts, whose parts 1 to 4 run, then uploads B and C of three parts each, in that
        // order, which hold no slot
        val gates = PartGates()
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"), created("mpu-c"))
        engine.transport.script(UPLOAD_PART, *Array(7) { gates.answer })
        engine.transport.script(ABORT, aborted, aborted, aborted)
        val uploads = listOf("a.mov" to 6, "b.mov" to 3, "c.mov" to 3).map { (name, parts) ->
            engine.upload(name, parts).also { runCurrent() }
        }
        partsMade(engine.transport) shouldContainExactlyInAnyOrder (1..4).map { A to it }

        // When / Then: as A's parts 1, 2 and 3 complete, the first freed slot goes to B, which came before C, the
        // second to C, which holds fewest, the third to A, since all three hold one and A came first
        listOf(1 to (B to 1), 2 to (C to 1), 3 to (A to 5)).forEach { (part, next) ->
            withClue("after A's part $part") {
                gates.upload(A, part)
                runCurrent()
                partsMade(engine.transport).last() shouldBe next
            }
        }

        // And: cancelled, each is aborted
        uploads.forEach { it.cancel() }
        uploads.forEach { it.result().shouldBeFailure() }
        runCurrent()
        engine.transport.abortedUploads shouldContainExactlyInAnyOrder listOf("mpu-a", "mpu-b", "mpu-c")
    }

    @Test
    fun `a pause frees its slots at once, though its stopped parts are still sending`() = engineTest { engine ->
        // Given: an upload A of four parts whose four parts run on past a stop, as parts S3 is answering would, and
        // an upload B of two parts waiting for a slot
        val sending = PartGates(holdThroughCancel = true)
        val waiting = PartGates()
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(4) { sending.answer }, *Array(2) { waiting.answer })
        engine.transport.script(COMPLETE, completed(), completed())
        val first = engine.upload("a.mov", 4)
        runCurrent()
        val second = engine.upload("b.mov", 2)
        runCurrent()

        // When: A is paused
        first.pause()
        runCurrent()

        // Then: B's two parts run at once while A's stopped parts still send, so the pause itself freed A's slots
        first.state shouldBe S3TransferState.PAUSED
        partsMade(engine.transport).drop(4) shouldContainExactlyInAnyOrder listOf(B to 1, B to 2)
        engine.transport.callsOf(UPLOAD_PART).take(4).forEach { it.ended shouldBe false }
        engine.bucketCoordinator.snapshot().run {
            slotsInUse shouldBe 2
            slotsHeld[TransferId(first.transferId)] shouldBe 0
        }

        // And: once A's stopped parts return their ETags, which count (T6), S3 holds every part, and A completes
        // though paused; B completes too
        (1..4).forEach { sending.upload(A, it) }
        first.result().shouldBeSuccess()
        (1..2).forEach { waiting.upload(B, it) }
        second.result().shouldBeSuccess()
        engine.transport.callsOf(UPLOAD_PART).size shouldBe 6
    }

    @Test
    fun `a paused upload's slots go to another upload, and its resume takes the slots left`() = engineTest { engine ->
        // Given: an upload A of four parts whose four parts run, and an upload B of two parts waiting for a slot
        val gates = PartGates()
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(8) { gates.answer })
        engine.transport.script(ABORT, aborted, aborted)
        val first = engine.upload("a.mov", 4)
        runCurrent()
        val second = engine.upload("b.mov", 2)
        runCurrent()

        // When: A is paused, and its stopped parts end
        first.pause()
        runCurrent()

        // Then: B's two parts run, and A holds no slot
        partsMade(engine.transport).drop(4) shouldContainExactlyInAnyOrder listOf(B to 1, B to 2)
        engine.bucketCoordinator.snapshot().slotsHeld[TransferId(first.transferId)] shouldBe 0

        // When: A is resumed
        first.resume()
        runCurrent()

        // Then: A's parts 1 and 2 start again, as their second attempts, in the two slots left
        partsMade(engine.transport).drop(6) shouldBe listOf(A to 1, A to 2)
        engine.bucketCoordinator.snapshot().attempts.getValue(TransferId(first.transferId)).map { it.attempt } shouldBe
            listOf(2, 2)
        engine.bucketCoordinator.snapshot().slotsInUse shouldBe 4

        // And: cancelled, both are aborted
        listOf(first, second).forEach { it.cancel() }
        listOf(first, second).forEach { it.result().shouldBeFailure() }
        runCurrent()
        engine.transport.abortedUploads shouldContainExactlyInAnyOrder listOf("mpu-a", "mpu-b")
    }

    @Test
    fun `a paused upload's stops that never end are forgotten at 30 seconds`() = engineTest { engine ->
        // Given: an upload A of four parts whose four parts run on past a stop and don't end, and an upload B of two
        // parts waiting for a slot
        val sending = PartGates(holdThroughCancel = true)
        val waiting = PartGates()
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(4) { sending.answer }, *Array(2) { waiting.answer })
        engine.transport.script(ABORT, aborted, aborted)
        val first = engine.upload("a.mov", 4)
        runCurrent()
        val second = engine.upload("b.mov", 2)
        runCurrent()
        val id = TransferId(first.transferId)

        // When: A is paused at 0 s, and the clock reaches 29 s, then 30 s
        first.pause()
        runCurrent()
        val running = partsMade(engine.transport).drop(4)
        advanceTo(29.0)
        val early = engine.bucketCoordinator.snapshot().attempts.getValue(id).size
        advanceTo(30.0)

        // Then: B's parts ran at once; A's four stops were kept until 30 s, when A took them as ended and the
        // coordinator forgot them (T6, Swift's 0bd41d251); A stays paused
        running shouldContainExactlyInAnyOrder listOf(B to 1, B to 2)
        early shouldBe 4
        engine.bucketCoordinator.snapshot().attempts.getValue(id).shouldBeEmpty()
        first.state shouldBe S3TransferState.PAUSED

        // And: what the forgotten stops report then is dropped, so A stays paused with none of their ETags
        (1..4).forEach { sending.upload(A, it) }
        runCurrent()
        first.state shouldBe S3TransferState.PAUSED
        first.progress.first().transferredBytes shouldBe 0
        listOf(first, second).forEach { it.cancel() }
        listOf(first, second).forEach { it.result().shouldBeFailure() }
        runCurrent()
        engine.transport.abortedUploads shouldContainExactlyInAnyOrder listOf("mpu-a", "mpu-b")
    }

    @Test
    fun `parts a block cut short and a pause then stopped are forgotten at 30 seconds, as any stop is`() =
        engineTest { engine ->
            // Given: an upload of two parts whose parts run on past a cancel and don't end, as writes blocked in the
            // engine's socket would, and whose next attempts S3 takes
            val stuck = PartGates(holdThroughCancel = true)
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, stuck.answer, stuck.answer, partUploaded, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val operation = engine.upload("video.mov", 2)
            runCurrent()
            val id = TransferId(operation.transferId)

            // When: Data Saver blocks the network at 1 s, so the cut at 3 s stops both parts' attempts, which run on;
            // the upload is paused at 4 s
            advanceTo(1.0)
            engine.bucketCoordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(3.0)
            val atTheCut = operation.state
            advanceTo(4.0)
            operation.pause()
            runCurrent()

            // Then: the cut showed the upload waiting; the pause stopped the parts the cut had, which the upload awaits
            // as stops until 34 s, then takes as ended, so the coordinator forgets them (T6), the upload paused
            atTheCut shouldBe S3TransferState.WAITING
            advanceTo(33.999)
            engine.bucketCoordinator.snapshot().attempts.getValue(id).size shouldBe 2
            advanceTo(34.0)
            engine.bucketCoordinator.snapshot().attempts.getValue(id).shouldBeEmpty()
            operation.state shouldBe S3TransferState.PAUSED

            // And: their ETags, which then come, are dropped; once the block ends and the upload resumes, both parts
            // are sent again and it completes
            (1..2).forEach { stuck.upload(VIDEO, it) }
            runCurrent()
            operation.progress.first().transferredBytes shouldBe 0
            engine.bucketCoordinator.network(usable.copy(epoch = 1))
            operation.resume()
            operation.result().shouldBeSuccess()
            partsMade(engine.transport).size shouldBe 4
        }

    @Test
    fun `the slots are shared fairly between uploads and downloads`() = engineTest { engine ->
        // Given: an upload A of six parts, whose parts 1 to 4 run, then a downloadData D of the same bucket (PR 21),
        // then an upload B of three parts, which both wait for a slot
        val gates = PartGates()
        val read = CompletableDeferred<Unit>()
        val bytes = objectBytes(100)
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(9) { gates.answer })
        engine.transport.script(GET, waitsFor(read, serves(wholeObject(100), bytes)))
        engine.transport.script(ABORT, aborted, aborted)
        val first = engine.upload("a.mov", 6)
        runCurrent()
        val download = engine.client().downloadData(S3Path.fromString(D))
        runCurrent()
        val second = engine.upload("b.mov", 3)
        runCurrent()
        engine.transport.callsOf(GET).shouldBeEmpty()

        // When / Then: as A's parts 1, 2 and 3 complete, the first freed slot goes to D, which holds none and came
        // before B; the second to B, which holds none; the third to A, since all three hold one and A came first
        gates.upload(A, 1)
        runCurrent()
        engine.transport.callsOf(GET).size shouldBe 1
        gates.upload(A, 2)
        runCurrent()
        partsMade(engine.transport).last() shouldBe (B to 1)
        gates.upload(A, 3)
        runCurrent()
        partsMade(engine.transport).last() shouldBe (A to 5)
        engine.bucketCoordinator.snapshot().slotsInUse shouldBe 4

        // And: the download completes with the object's bytes; the uploads, cancelled, are aborted
        read.complete(Unit)
        download.result().shouldBeSuccess().data.data shouldBe bytes
        listOf(first, second).forEach { it.cancel() }
        listOf(first, second).forEach { it.result().shouldBeFailure() }
        runCurrent()
        engine.transport.abortedUploads shouldContainExactlyInAnyOrder listOf("mpu-a", "mpu-b")
    }

    @Test
    fun `a stop of the run gate doesn't cancel the parts in flight`() = engineTest { engine ->
        // Given: an upload of two parts whose parts run
        val gates = PartGates()
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, gates.answer, gates.answer)
        engine.transport.script(COMPLETE, completed())
        val operation = engine.upload("video.mov", 2)
        runCurrent()

        // When: the process loses its grant, as a hold run's stop or a move to the background takes it (§5.8)
        engine.bucketCoordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        runCurrent()

        // Then: neither part's call was cancelled; they run on (rule 2)
        engine.transport.callsOf(UPLOAD_PART).forEach {
            it.cancelled shouldBe false
            it.ended shouldBe false
        }

        // When: S3 takes both parts
        (1..2).forEach { gates.upload("public/video.mov", it) }
        runCurrent()

        // Then: they count, and the Complete waits for the gate, the upload showing waiting
        engine.transport.callsOf(COMPLETE).shouldBeEmpty()
        operation.progress.first().state shouldBe S3TransferState.WAITING

        // And: once the gate opens, the Complete goes and the upload completes
        engine.bucketCoordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
        operation.result().shouldBeSuccess()
        engine.transport.callsOf(COMPLETE).size shouldBe 1
    }

    private companion object {
        const val A = "public/a.mov"
        const val B = "public/b.mov"
        const val C = "public/c.mov"
        const val D = "public/d.mov"
        const val VIDEO = "public/video.mov"
        const val PART_SIZE = 5L * 1_024 * 1_024
    }
}
