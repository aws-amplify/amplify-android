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

import androidx.work.ExistingWorkPolicy.REPLACE
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.PartGates
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.create
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.part
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.region
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestResult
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
 * uploadFile's multipart route through a client, on the engine's coordinator with a fake transport and virtual time
 * (§5.15): the Create's headers and none on the parts, each part a region of the file sent in place, the client's
 * part size, progress, the value, the checks before any request, no part before the upload ID's write is done, PR 20's
 * hold, and the run gate's moves, which the parts' watchdog follows through the upload's machine (gate 0c).
 * Swift's MultipartUploadTests ported by name where they port; part copies, presigned URLs and the SSE route don't
 * (D41, D47, D16). Robolectric, since a client builds an SDK client.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)
    private val target = ObjectTarget(bucketScope, KEY, accelerate = false)
    private val twenty = S3StallTimeout.Interval(20.seconds)
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    // A hidden process whose hold run is attached, so the gate is open (§5.8).
    private val underHold = RunGate(GrantState(visible = false, holdAttached = true, epoch = 0), usable)

    // A client on the engine whose threshold is 100 bytes, its transfers through the engine's fake transport.
    private fun EngineHarness.client(options: AmplifyS3ClientOptions = AmplifyS3ClientOptions { threshold() }) =
        testClient(options = options, runtime = runtime)

    private fun AmplifyS3ClientOptions.Builder.threshold() {
        multipartUploadThreshold = 100
    }

    // A file of [size] bytes; past a mebibyte a sparse one, which no transport reads.
    private fun file(size: Long, name: String = "video.mov"): File = if (size > MIB) {
        sparseFile(folder.root, name, size)
    } else {
        File(folder.root, name).apply { writeBytes(ByteArray(size.toInt()) { (it % 251).toByte() }) }
    }

    // Scripts a Create, [parts] parts that succeed and a Complete.
    private fun EngineHarness.scriptUpload(parts: Int) {
        transport.script(CREATE, created())
        transport.script(UPLOAD_PART, *Array(parts) { partUploaded })
        transport.script(COMPLETE, completed())
    }

    private suspend fun S3Operation<*>.snapshot(): S3TransferProgress = progress.first()

    // An upload of two parts of 5 MiB, watched for 20 s.
    private fun EngineHarness.uploadTwoParts(): S3Operation<S3UploadResult> =
        client().uploadFile(path, file(10 * MIB), S3UploadFileOptions { progressStallTimeout = twenty })

    // An UploadPart that moves no byte and never answers, unless it is cancelled.
    private fun quiet(): Answer = waitsFor(CompletableDeferred(), partUploaded)

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).roundToLong() - currentTime)
        runCurrent()
    }

    // MARK: The requests

    @Test
    fun `the Create carries the object's headers and the parts carry none`() = engineTest { engine ->
        // Given: a client whose threshold is 100 bytes, and a file of 5 MiB and a byte
        engine.scriptUpload(parts = 2)
        val local = file(5 * MIB + 1)
        val kms = S3ServerSideEncryption.awsKms("key-1")
        val options = S3UploadFileOptions {
            contentType = "video/quicktime"
            metadata = mapOf("camera" to "X100", "caption" to "Café")
            serverSideEncryption = kms
        }

        // When
        engine.client().uploadFile(path, local, options).result().shouldBeSuccess()

        // Then: a Create of the key in the client's bucket with the content type, the metadata as given, which the
        // transport encodes, and the KMS key; then the two parts of upload mpu-1, of 5 MiB and of one byte, each a
        // region of the file sent in place, with nothing of the object's (D16, D17); then the Complete of both, in
        // number order, with their ETags
        engine.transport.calls.map { it.operation } shouldBe listOf(CREATE, UPLOAD_PART, UPLOAD_PART, COMPLETE)
        engine.transport.callsOf(CREATE).single().create shouldBe CreateRequest(
            target,
            "video/quicktime",
            mapOf("camera" to "X100", "caption" to "Café"),
            kms
        )
        val parts = engine.transport.callsOf(UPLOAD_PART)
        parts.map { it.part } shouldBe listOf(
            PartRequest(target, "mpu-1", 1, 5 * MIB),
            PartRequest(target, "mpu-1", 2, 1)
        )
        parts.map { Triple(it.region.file, it.region.start, it.region.endInclusive) } shouldBe listOf(
            Triple(local, 0L, 5 * MIB - 1),
            Triple(local, 5 * MIB, 5 * MIB)
        )
        engine.transport.callsOf(COMPLETE).single().complete.run {
            uploadId shouldBe "mpu-1"
            this.parts shouldBe listOf(CompletedPart(1, "\"etag-1\""), CompletedPart(2, "\"etag-2\""))
        }
    }

    @Test
    fun `server-side encryption goes on the Create only`() = engineTest { engine ->
        // Given: uploads of 101 bytes with SSE-S3, SSE-KMS and a customer managed key, and none
        val encryptions = listOf(
            S3ServerSideEncryption.AES256,
            S3ServerSideEncryption.AWS_KMS,
            S3ServerSideEncryption.awsKms("alias/uploads"),
            null
        )
        encryptions.forEach { _ -> engine.scriptUpload(parts = 1) }
        val client = engine.client()

        // When
        encryptions.forEachIndexed { index, sse ->
            client.uploadFile(path, file(101, "file-$index.bin"), S3UploadFileOptions { serverSideEncryption = sse })
                .result().shouldBeSuccess()
        }

        // Then: each Create asks for its encryption and key; no part carries any (PartRequest has no field for it)
        engine.transport.callsOf(CREATE).map { it.create.sse } shouldBe encryptions
        engine.transport.callsOf(UPLOAD_PART).size shouldBe encryptions.size
    }

    @Test
    fun `an accelerated upload's parts go accelerated, and its records keep that and its own stall timeout`() =
        engineTest { engine ->
            // Given: a client whose threshold is 100 bytes, and an upload of two parts with acceleration and its stall
            // timeout turned off
            engine.scriptUpload(parts = 2)
            val options = S3UploadFileOptions {
                useAccelerateEndpoint = true
                progressStallTimeout = S3StallTimeout.Disabled
            }

            // When
            engine.client().uploadFile(path, file(5 * MIB + 1), options).result().shouldBeSuccess()

            // Then: each part's target is accelerated, as only a data request's is taken (D33, TransferClientsTest);
            // every record says so and keeps the upload's own stall timeout, which a relaunch watches with
            engine.transport.callsOf(UPLOAD_PART).map { it.part.target.accelerate } shouldBe listOf(true, true)
            engine.store.upserted.map { it.accelerate }.distinct() shouldBe listOf(true)
            engine.store.upserted.map { it.stallTimeout }.distinct() shouldBe listOf(S3StallTimeout.Disabled)
        }

    @Test
    fun `a name, a content type, metadata or a KMS key ID the Create can't carry fails before any request`() =
        engineTest { engine ->
            // Given: a client whose threshold is 100 bytes, and uploads of 101 bytes with the metadata name "café",
            // the content type "text/plain; name=résumé", 560 "東" of metadata, 2,263 bytes as the Create sends it,
            // and an empty KMS key ID, each with the value no text of it may hold; an empty key ID holds none
            val client = engine.client()
            val cases = listOf(
                Triple(S3UploadFileOptions { metadata = mapOf("café" to "x") }, "U+00E9", "café"),
                Triple(S3UploadFileOptions { contentType = "text/plain; name=résumé" }, "U+00E9", "résumé"),
                Triple(S3UploadFileOptions { metadata = mapOf("description" to "東".repeat(560)) }, "2263 bytes", "東"),
                Triple(
                    S3UploadFileOptions {
                        serverSideEncryption = S3ServerSideEncryption.awsKms("")
                    },
                    "is empty",
                    null
                )
            )

            cases.forEachIndexed { index, (options, text, secret) ->
                withClue(text) {
                    // When
                    val error = client.uploadFile(path, file(101, "file-$index.bin"), options).result()
                        .shouldBeFailure().error

                    // Then: validation, its text naming the character or the size, and no text of it the value
                    error.shouldBeInstanceOf<AmplifyS3ValidationException>()
                    error.message.orEmpty() shouldContain text
                    secret?.let { value ->
                        listOf(error.message, error.recoverySuggestion, error.toString()).forEach {
                            it.orEmpty() shouldNotContain value
                        }
                    }
                }
            }

            // And: nothing was sent or saved
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }

    @Test
    fun `a file over the threshold is a multipart upload`() = engineTest { engine ->
        // Given: a client whose threshold is 100 bytes, and a file of 101 bytes
        engine.scriptUpload(parts = 1)
        val local = file(101)

        // When
        engine.client().uploadFile(path, local).result().shouldBeSuccess()

        // Then: a Create, one part with every byte, and a Complete of part 1
        engine.transport.calls.map { it.operation } shouldBe listOf(CREATE, UPLOAD_PART, COMPLETE)
        engine.transport.callsOf(UPLOAD_PART).single().run {
            part shouldBe PartRequest(target, "mpu-1", 1, 101)
            region.start shouldBe 0
            region.endInclusive shouldBe 100
        }
        engine.transport.callsOf(COMPLETE).single().complete.parts shouldBe listOf(CompletedPart(1, "\"etag-1\""))
    }

    @Test
    fun `the client's part size splits the file`() = engineTest { engine ->
        // Given: a client whose threshold is 100 bytes and whose part size is 6 MiB, and a file of 12 MiB
        engine.scriptUpload(parts = 2)
        val client = engine.client(
            AmplifyS3ClientOptions {
                threshold()
                multipartUploadPartSize = 6 * MIB
            }
        )

        // When
        val operation = client.uploadFile(path, file(12 * MIB))
        operation.result().shouldBeSuccess()

        // Then: two parts of 6 MiB, the first and the last half of the file, and every record has the part size
        engine.transport.callsOf(UPLOAD_PART).map { it.region.start to it.region.endInclusive } shouldBe listOf(
            0L to 6 * MIB - 1,
            6 * MIB to 12 * MIB - 1
        )
        engine.store.upserted.map { it.partSize }.distinct() shouldBe listOf(6 * MIB)
    }

    @Test
    fun `parts that S3 takes out of order are completed in number order`() = engineTest { engine ->
        // Given: an upload of three parts, whose parts wait at gates of their own
        val gates = PartGates()
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, *Array(3) { gates.answer })
        engine.transport.script(COMPLETE, completed())
        val operation = engine.client().uploadFile(path, file(10 * MIB + 1))
        runCurrent()

        // When: S3 takes parts 3, 1 and 2, in that order
        listOf(3, 1, 2).forEach {
            gates.upload(KEY, it)
            runCurrent()
        }

        // Then: the Complete names them by number, in order, each with its own ETag
        operation.result().shouldBeSuccess()
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.number to it.eTag } shouldBe
            (1..3).map { it to "\"etag-$it\"" }
    }

    // MARK: Progress and the value

    @Test
    fun `progress counts the parts' bytes out of the file's size`() = engineTest { engine ->
        // Given: an upload of a file of 5 MiB and a byte, whose part 1 sends 1 MiB, waits, then sends the rest, and
        // whose part 2 waits
        val rest = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val size = 5 * MIB + 1
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            moves(MIB, then = waitsFor(rest, moves(4 * MIB, then = partUploaded))),
            waitsFor(second, moves(1, then = partUploaded))
        )
        engine.transport.script(COMPLETE, completed())
        val operation = engine.client().uploadFile(path, file(size))
        runCurrent()

        // When: part 1 sends its first mebibyte, then its rest, then part 2 its byte
        val sending = operation.snapshot()
        rest.complete(Unit)
        runCurrent()
        val first = operation.snapshot()
        second.complete(Unit)
        operation.result().shouldBeSuccess()

        // Then: 1 MiB in progress, then 5 MiB, then every byte, completed
        sending shouldBe S3TransferProgress(MIB, size, S3TransferState.IN_PROGRESS)
        first.transferredBytes shouldBe 5 * MIB
        operation.progress.toList() shouldBe listOf(S3TransferProgress(size, size, S3TransferState.COMPLETED))
    }

    @Test
    fun `the value is the object from the Complete's output`() = engineTest { engine ->
        // Given: an upload of 101 bytes with a content type and metadata, whose Complete returns an ETag and a version
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded)
        engine.transport.script(COMPLETE, completed("\"etag-mpu\"", "version-7"))
        val options = S3UploadFileOptions {
            contentType = "video/quicktime"
            metadata = mapOf("camera" to "X100")
        }

        // When
        val item = engine.client().uploadFile(path, file(101), options).result().shouldBeSuccess().data.item

        // Then: the key, the file's size, the Complete's ETag and version ID, the content type and metadata as given,
        // and no date, which a Complete has none of
        item shouldBe S3Item(
            path = KEY,
            size = 101,
            eTag = "\"etag-mpu\"",
            contentType = "video/quicktime",
            metadata = mapOf("camera" to "X100"),
            versionId = "version-7"
        )
        item.lastModified.shouldBeNull()
    }

    @Test
    fun `a file without a content type is sent and reported as octet-stream`() = engineTest { engine ->
        // Given: an upload of 101 bytes without a content type
        engine.scriptUpload(parts = 1)

        // When
        val item = engine.client().uploadFile(path, file(101)).result().shouldBeSuccess().data.item

        // Then: the Create sends application/octet-stream, and the item reports it (D17)
        engine.transport.callsOf(CREATE).single().create.contentType shouldBe "application/octet-stream"
        item.contentType shouldBe "application/octet-stream"
    }

    // MARK: The upload ID's write

    @Test
    fun `no part starts before the upload ID's write is acknowledged`(): TestResult {
        val write = CompletableDeferred<Unit>()
        val store = RecordingTransferStore().apply {
            holding = { line -> write.takeIf { line.endsWith(" 2 waiting") } }
        }
        return engineTest(store = store) { engine ->
            // Given: an upload of 101 bytes, whose store holds the write with the upload ID (§5.22)
            engine.scriptUpload(parts = 1)
            val operation = engine.client().uploadFile(path, file(101))
            runCurrent()

            // When: the Create has returned, and the write is held
            val held = engine.transport.calls.map { it.operation }
            write.complete(Unit)
            operation.result().shouldBeSuccess()

            // Then: only the Create was sent while the write was held; the part followed its acknowledgement
            held shouldBe listOf(CREATE)
            engine.transport.calls.map { it.operation } shouldBe listOf(CREATE, UPLOAD_PART, COMPLETE)
            engine.store.upserted[1].uploadId shouldBe "mpu-1"
        }
    }

    // MARK: The hold (PR 20)

    @Test
    fun `a multipart upload waits for WorkManager's probe, then a hold run keeps it going while the app is hidden`() =
        engineTest(
            // The app is known to be hidden, so only an attached hold run opens the gate (§5.8)
            gate = {
                RunGate(
                    GrantState(visible = false, holdAttached = false, epoch = 0),
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)
                )
            },
            holds = true
        ) { engine ->
            // Given: WorkManager's probe held, and an upload of two parts that S3 takes
            val fake = checkNotNull(engine.holds)
            val probe = CompletableDeferred<Unit>()
            fake.probeGate = probe
            engine.scriptUpload(parts = 2)
            val coordinator = engine.runtime.registry.coordinator(bucketScope)

            // When: it uploads while the probe is out
            val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
            runCurrent()

            // Then: persisted, it waits for WorkManager's answer before its machine starts, so nothing was saved, asked
            // of WorkManager or sent (D53)
            coordinator.snapshot().awaitingWorkManager shouldBe listOf(TransferId(operation.transferId))
            operation.state shouldBe S3TransferState.WAITING
            engine.store.writes.shouldBeEmpty()
            fake.queries.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()

            // When: WorkManager is found
            fake.probeGate = null
            probe.complete(Unit)
            runCurrent()

            // Then: it started, inspected its file and saved its first record once its key resolved; it counts for the
            // hold, which rose at once: one query of its scope, then one expedited REPLACE; its Create waits for the
            // gate, which the hidden app keeps closed
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 waiting")
            coordinator.snapshot().holdRunnable shouldBe 1
            fake.queries shouldBe listOf(bucketScope)
            fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            engine.transport.calls.shouldBeEmpty()
            operation.state shouldBe S3TransferState.WAITING

            // When: WorkManager runs the work, whose run attaches, and the grant hears it, the app still hidden
            fake.start(bucketScope)
            runCurrent()
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 0))
            val result = operation.result()

            // Then: the Create, both parts and the Complete went, and the upload completed, runnable no more
            result.shouldBeSuccess().data.item.size shouldBe 5 * MIB + 1
            engine.transport.calls.map { it.operation } shouldBe listOf(CREATE, UPLOAD_PART, UPLOAD_PART, COMPLETE)
            coordinator.snapshot().holdRunnable shouldBe 0
        }

    @Test
    fun `a stop of the hold run saves nothing for a multipart upload, and cancels no part`() =
        engineTest(holds = true) { engine ->
            // Given: an upload of two parts whose second waits for S3, the first taken, and the hold run started for it
            val fake = checkNotNull(engine.holds)
            val second = CompletableDeferred<Unit>()
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded, waitsFor(second, partUploaded))
            engine.transport.script(COMPLETE, completed())
            val operation = engine.client().uploadFile(path, file(5 * MIB + 1))
            runCurrent()
            val run = fake.start(bucketScope)
            runCurrent()
            val written = engine.store.writes

            // When: WorkManager stops the run, and S3 then takes the second part
            fake.stop(run)
            runCurrent()
            val atTheStop = engine.store.writes
            second.complete(Unit)
            val result = operation.result()

            // Then: the stop wrote nothing and cancelled nothing, as the parts go in place and the record already holds
            // the upload ID and the part S3 took (§5.9): the second part ran on, and the Complete completed the upload
            written shouldBe listOf(
                "upsert ${operation.transferId} 1 waiting",
                "upsert ${operation.transferId} 2 waiting",
                "part ${operation.transferId} 1 3"
            )
            atTheStop shouldBe written
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(false, false)
            result.shouldBeSuccess()
            engine.transport.callsOf(COMPLETE).size shouldBe 1
        }

    // MARK: The run gate (gate 0c)

    @Test
    fun `a block a second before quiet parts' window ends holds their watchdog, so the cut, not a stall, ends them`() =
        engineTest(gate = { underHold }, random = fixedRandom(0.5)) { engine ->
            // Given: a background upload of two parts under a hold run, with a 20 s stall timeout, whose UploadParts
            // move no byte, so its watchdog's window, open from 10 s, ends at 20 s
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, quiet(), quiet(), partUploaded, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val operation = engine.uploadTwoParts()
            runCurrent()
            engine.transport.callsOf(UPLOAD_PART).size shouldBe 2

            // When: at 19 s Data Saver blocks the network, and WorkManager stops the hold run 6 ms later, as on the 34
            // image (spike S6)
            advanceTo(19.0)
            coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(19.006)
            coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

            // Then: the upload's machine gave the change to its multipart upload, whose watchdog the closed gate held,
            // so the window's end at 20 s, which would fail the upload with the stall error and abort it, stalled
            // nothing
            advanceTo(20.999)
            operation.state shouldBe S3TransferState.IN_PROGRESS
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(false, false)

            // When: the block reaches 2 s
            advanceTo(21.0)

            // Then: the cut stopped both UploadParts, uncounted, and the upload waits for the gate, sending nothing for
            // a minute
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(true, true)
            operation.state shouldBe S3TransferState.WAITING
            advanceTo(81.0)
            engine.transport.callsOf(UPLOAD_PART).size shouldBe 2

            // When: Data Saver is turned off, and the hold run starts again
            coordinator.network(usable.copy(epoch = 1))
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))

            // Then: both parts were sent again, each after its file check, and the Complete completed the upload, with
            // nothing aborted
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
            engine.transport.calls.map { it.operation } shouldBe
                listOf(CREATE, UPLOAD_PART, UPLOAD_PART, UPLOAD_PART, UPLOAD_PART, COMPLETE)
        }

    @Test
    fun `a dead connection after a thaw stalls the parts as an uncounted interruption, and they are sent again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload of two parts with a 20 s stall timeout, whose UploadParts each send 1 MiB at 1 s
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, quiet(), quiet(), partUploaded, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val operation = engine.uploadTwoParts()
            runCurrent()
            val counters = engine.transport.callsOf(UPLOAD_PART).map { checkNotNull(it.counter) }
            advanceTo(1.0)
            counters.forEach { it.add(MIB) }
            runCurrent()

            // When: at 2 s the app goes HOME with no hold run, which closes the gate but, on Android 14, blocks no
            // network, so the parts run on; each sends 1 MiB more behind the closed gate at 5 s, and then the process
            // is frozen until 100 s
            advanceTo(2.0)
            coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTo(5.0)
            counters.forEach { it.add(MIB) }
            advanceTo(100.0)

            // Then: though no byte moved for 95 s, nothing stalled behind the closed gate, which held the watchdog
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(false, false)
            operation.state shouldBe S3TransferState.IN_PROGRESS

            // When: at the thaw each part pushes 1 MiB more, still below its 5 MiB, into a connection that died
            // meanwhile, and 16 ms later a hold run attaches, which opens the gate; then nothing more moves, as in
            // s6-api34-datasaver-plan's fourth stall
            counters.forEach { it.add(MIB) }
            runCurrent()
            advanceTo(100.016)
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            runCurrent()

            // Then: the reopening armed a full interval, so nothing stalls before 120.016 s
            advanceTo(120.015)
            operation.state shouldBe S3TransferState.IN_PROGRESS

            // When: that interval passes with the gate open
            advanceTo(120.016)

            // Then: the stall, of parts the gate had closed on, was an uncounted interruption, not the stall error:
            // both UploadParts were cancelled, and the upload waits out each part's uncounted backoff
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(true, true)
            operation.state shouldBe S3TransferState.WAITING

            // And: once those backoffs' 0.375 s are over, not a counted one's 0.25 s, the file is checked and both
            // parts are sent again, and the Complete completes the upload, with nothing aborted
            advanceTo(120.390)
            engine.transport.callsOf(UPLOAD_PART).size shouldBe 2
            advanceTo(120.391)
            engine.transport.callsOf(UPLOAD_PART).size shouldBe 4
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-mpu\""
            engine.transport.calls.last().operation shouldBe COMPLETE
        }

    @Test
    fun `the same 20 s with the gate open, and no epoch changed, is a stall that fails the upload and aborts it`() =
        engineTest(gate = { underHold }) { engine ->
            // Given: the same background upload, under a hold run, whose UploadParts move no byte
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, quiet(), quiet())
            engine.transport.script(ABORT, aborted)
            val operation = engine.uploadTwoParts()
            runCurrent()

            // When: 20 s pass with the gate open and neither epoch changed
            advanceTo(19.999)
            operation.state shouldBe S3TransferState.IN_PROGRESS
            advanceTo(20.0)

            // Then: the upload stalled: it stopped both UploadParts and, once they ended, failed with the stall error
            // (§5.19) and aborted the upload
            val error = operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.message shouldBe "The upload made no progress for 20 seconds, so it was stopped."
            operation.state shouldBe S3TransferState.FAILED
            engine.transport.callsOf(UPLOAD_PART).map { it.cancelled } shouldBe listOf(true, true)
            runCurrent()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
        }

    private companion object {
        const val KEY = "public/video.mov"
        const val MIB = 1_024L * 1_024
    }
}
