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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.testContext
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

/**
 * The single-part upload machine on its own (§5.14, §5.15): Swift's UploadMachineTests ported by name where the logic
 * ports, a task read as an attempt and a presign as a slot's grant, plus Android's own slot, identity and run-gate
 * rules. Every call runs in a pump task, as a coordinator runs machine code (§7 rule 4).
 */
class UploadMachineTest {
    private val id = TransferId("upload-1")
    private val local = File("/data/user/0/com.example/files/photo.jpg")
    private val sixty = S3StallTimeout.Interval(60.seconds)

    private fun nanos(seconds: Double) = (seconds * 1_000_000_000).toLong()

    // A context at [seconds] of the clock, whose retries back off by half of each bound.
    private fun at(seconds: Double) = MachineContext(nanos(seconds), EPOCH_MS, RetryPolicy(fixedRandom(0.5)))

    private val context = at(0.0)

    private fun tag(attempt: Int) = AttemptTag(id, 0, attempt)

    // A regular file's identity: [size] bytes, modified at [mtimeNs], with inode [inode].
    private fun identity(size: Long = 100, mtimeNs: Long = 1_000, inode: Long = 7) =
        SourceIdentity(size, mtimeNs, ctimeNs = mtimeNs + 1, inode = inode, device = 65_056, mode = REGULAR_FILE)

    private fun request(
        threshold: Long = 1_000,
        local: File = this.local,
        contentType: String = "image/jpeg",
        metadata: Map<String, String> = mapOf("camera" to "X100"),
        sse: S3ServerSideEncryption? = null,
        stallTimeout: S3StallTimeout? = null,
        accelerate: Boolean = false,
        partSize: Long = PART_SIZE
    ) = UploadRequest(
        id = id,
        path = S3Path.fromString(KEY),
        local = local,
        scope = photos,
        accelerate = accelerate,
        contentType = contentType,
        metadata = metadata,
        sse = sse,
        stallTimeout = stallTimeout,
        multipartUploadThreshold = threshold,
        multipartUploadPartSize = partSize
    )

    // A machine whose file is the same while its identity is equal, unless a test passes its own rule.
    private fun machine(
        request: UploadRequest = request(),
        watchdog: StallWatchdog? = null,
        sameFile: (SourceIdentity, SourceIdentity, File) -> Boolean = { stored, now, _ -> stored == now }
    ) = UploadMachine(request, watchdog, sameFile)

    // A machine whose first attempt runs, started at [now], of a file of [size] bytes.
    private fun runningMachine(
        machine: UploadMachine = machine(),
        size: Long = 100,
        now: MachineContext = context
    ): UploadMachine {
        machine.transition(TransferEvent.Start, now)
        machine.transition(TransferEvent.Inspected(identity(size)), now)
        machine.transition(TransferEvent.Resolved(KEY), now)
        machine.transition(TransferEvent.SlotGranted(tag(1)), now)
        check(machine.phase == UploadMachine.Phase.Running(tag(1)))
        return machine
    }

    // Starts attempt [next] once this machine's backoff is due: the Due at its deadline, the inspection, the grant.
    private fun UploadMachine.retry(next: Int) {
        val due = MachineContext(checkNotNull(deadline), EPOCH_MS, RetryPolicy(fixedRandom(0.5)))
        transition(TransferEvent.Due, due)
        transition(TransferEvent.Inspected(identity(100)), due)
        transition(TransferEvent.SlotGranted(tag(next)), due)
        check(phase == UploadMachine.Phase.Running(tag(next)))
    }

    private fun ended(attempt: Int, outcome: AttemptOutcome, countable: Boolean = true) =
        TransferEvent.AttemptEnded(tag(attempt), outcome, countable)

    private fun uploaded(eTag: String = "\"etag\"", versionId: String? = "version-1") =
        AttemptOutcome.Put(PutOutcome(eTag, versionId))

    private fun unavailable() = AttemptOutcome.Failed(s3Failure(503))

    private fun progress(attempt: Int, bytes: Long) = TransferEvent.Progress(tag(attempt), bytes)

    private fun command(command: TransferCommand) = TransferEvent.Command(command)

    // Each action as a line: "inspect", "resolve", "want 1", "put 1", "stop 1", "cancel 1", "save paused for PAUSED",
    // "finish completed", "finish cancelled" or "finish failed"; a multipart upload's "create", "part 2.1", "want 2.1",
    // "save waiting for UPLOAD_ID confirmed" and "abort mpu-1".
    private fun describe(actions: List<TransferAction>): List<String> = actions.map { action ->
        when (action) {
            is TransferAction.Inspect -> "inspect"
            is TransferAction.ResolveKey -> "resolve"
            is TransferAction.WantSlot -> "want ${action.tag.label}"
            is TransferAction.StartAttempt -> when (action.request) {
                is AttemptRequest.Create -> "create"
                is AttemptRequest.UploadPart -> "part ${action.tag.label}"
                else -> "put ${action.tag.label}"
            }
            is TransferAction.StopAttempt -> "stop ${action.tag.label}"
            is TransferAction.CancelAttempt -> "cancel ${action.tag.label}"
            is TransferAction.AbortUpload -> "abort ${action.request.uploadId}"
            is TransferAction.Persist ->
                "save ${action.record.status.storedName} for ${action.reason}" +
                    if (action.confirm) " confirmed" else ""
            is TransferAction.Finish -> "finish " + when (val outcome = action.outcome) {
                is Result.Success -> "completed"
                is Result.Failure -> if (outcome.error is AmplifyS3CancelledException) "cancelled" else "failed"
            }
            else -> action.javaClass.simpleName
        }
    }

    private fun UploadMachine.describe(event: TransferEvent, at: MachineContext = context) =
        describe(transition(event, at))

    // A single-part attempt as its number; a part's as "part.attempt".
    private val AttemptTag.label: String
        get() = if (part == 0) "$attempt" else "$part.$attempt"

    // Part [part]'s [attempt].
    private fun partTag(part: Int, attempt: Int = 1) = AttemptTag(id, part, attempt)

    // A machine whose file of [size] bytes went to a multipart upload, created as mpu-1, whose write is done and whose
    // file was inspected again, so it wants a slot for part 1.
    private fun multipartMachine(
        machine: UploadMachine = machine(request(threshold = 100)),
        size: Long = 101
    ): UploadMachine {
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Inspected(identity(size)), context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
        machine.transition(TransferEvent.Saved(WriteReason.UPLOAD_ID), context)
        check(describe(machine.transition(TransferEvent.Inspected(identity(size)), context)) == listOf("want 1.1"))
        return machine
    }

    // The error a list of actions finishes with.
    private fun List<TransferAction>.error(): AmplifyS3Exception =
        filterIsInstance<TransferAction.Finish>().single().outcome.let { it as Result.Failure }.error

    private fun List<TransferAction>.record(): TransferRecord =
        filterIsInstance<TransferAction.Persist>().single().record

    // Runs [body] in a pump task, where machine code runs.
    private fun pumpTest(body: () -> Unit) = runTest(timeout = 10.seconds) {
        withContext(PumpDispatcher(StandardTestDispatcher(testScheduler))) { body() }
    }

    // MARK: The steps before the first attempt

    @Test
    fun `an upload inspects its file, resolves its key, saves its record and sends one PutObject in its slot`() =
        pumpTest {
            // Given: a machine for a JPEG with one metadata entry
            val machine = machine()

            // When / Then: the file is inspected, then the key resolved, then the first record saved and a slot wanted
            machine.describe(TransferEvent.Start) shouldBe listOf("inspect")
            machine.progress shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
            machine.describe(TransferEvent.Inspected(identity(100))) shouldBe listOf("resolve")
            machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.WAITING)
            val keyed = machine.transition(TransferEvent.Resolved(KEY), context)
            describe(keyed) shouldBe listOf("save waiting for KEY_RESOLVED", "want 1")

            // And: the slot's grant sends one PutObject of the whole file, with its headers
            val sent = machine.transition(TransferEvent.SlotGranted(tag(1)), context)
            describe(sent) shouldBe listOf("put 1")
            val put = sent.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.Put>()
            put.request shouldBe PutRequest(
                target = ObjectTarget(photos, KEY, accelerate = false),
                contentType = "image/jpeg",
                metadata = mapOf("camera" to "X100"),
                sse = null,
                contentLength = 100
            )
            put.body.shouldBeInstanceOf<UploadBody.FileRegion>().run {
                file shouldBe local
                start shouldBe 0
                endInclusive shouldBe 99
            }
            machine.progress.state shouldBe S3TransferState.IN_PROGRESS

            // And: its 2xx completes it with the object: the key, the file's size, S3's ETag and version ID, the
            // content type as sent and the metadata as given, with no date
            val done = machine.transition(ended(1, uploaded()), context)
            describe(done) shouldBe listOf("save completed for TERMINAL", "finish completed")
            done.last().shouldBeInstanceOf<TransferAction.Finish>().outcome shouldBe Result.Success(
                TransferValue.Upload(
                    S3UploadResult(
                        S3Item(
                            path = KEY,
                            size = 100,
                            eTag = "\"etag\"",
                            contentType = "image/jpeg",
                            metadata = mapOf("camera" to "X100"),
                            versionId = "version-1"
                        )
                    )
                )
            )
            machine.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
        }

    @Test
    fun `a file of the threshold's size is one PUT, one byte more is multipart, and an empty file is one PUT`() =
        pumpTest {
            // Given: machines whose threshold is 100 bytes, and one whose threshold is 0
            val atThreshold = machine(request(threshold = 100))
            val overThreshold = machine(request(threshold = 100))
            val empty = machine(request(threshold = 0))

            // When / Then: 100 bytes resolve their key on the single-part route, since only a file larger than the
            // threshold is multipart
            atThreshold.transition(TransferEvent.Start, context)
            atThreshold.describe(TransferEvent.Inspected(identity(100))) shouldBe listOf("resolve")
            atThreshold.phase shouldBe UploadMachine.Phase.Resolving(paused = false)

            // And: 101 bytes go to a multipart upload, which resolves the key and then creates the upload
            overThreshold.transition(TransferEvent.Start, context)
            overThreshold.describe(TransferEvent.Inspected(identity(101))) shouldBe listOf("resolve")
            overThreshold.phase shouldBe UploadMachine.Phase.Multipart
            overThreshold.describe(TransferEvent.Resolved(KEY)) shouldBe
                listOf("save waiting for KEY_RESOLVED", "create")

            // And: an empty file at a threshold of 0 is one PUT of no bytes
            empty.transition(TransferEvent.Start, context)
            empty.describe(TransferEvent.Inspected(identity(0))) shouldBe listOf("resolve")
            empty.transition(TransferEvent.Resolved(KEY), context)
            val put = empty.transition(TransferEvent.SlotGranted(tag(1)), context).single()
                .shouldBeInstanceOf<TransferAction.StartAttempt>().request.shouldBeInstanceOf<AttemptRequest.Put>()
            put.request.contentLength shouldBe 0
            put.body.length shouldBe 0
        }

    // MARK: The multipart route

    @Test
    fun `a file over the threshold creates its upload, saves the upload ID and part size, and checks the file first`() =
        pumpTest {
            // Given: a machine whose threshold is 100 bytes, for an accelerated JPEG with one metadata entry, a KMS
            // key and its own stall timeout
            val kms = S3ServerSideEncryption.awsKms("alias/uploads")
            val machine = machine(request(threshold = 100, sse = kms, stallTimeout = sixty, accelerate = true))
            machine.transition(TransferEvent.Start, context)

            // When / Then: its file of 101 bytes goes to a multipart upload, which resolves the key
            machine.describe(TransferEvent.Inspected(identity(101))) shouldBe listOf("resolve")
            machine.phase shouldBe UploadMachine.Phase.Multipart
            machine.progress shouldBe S3TransferProgress(0, 101, S3TransferState.WAITING)

            // And: its first record has the part size, SSE, acceleration and the upload's stall timeout, and its
            // Create carries the content type, the metadata and SSE, to the accelerated target the transport takes
            // only for parts (D33)
            val created = machine.transition(TransferEvent.Resolved(KEY), context)
            describe(created) shouldBe listOf("save waiting for KEY_RESOLVED", "create")
            created.record().run {
                kind shouldBe TransferKind.UPLOAD_FILE
                partSize shouldBe PART_SIZE
                totalBytes shouldBe 101
                sourceSize shouldBe 101
                localPath shouldBe local
                sse shouldBe StoredSse("aws:kms", "alias/uploads")
                accelerate shouldBe true
                stallTimeout shouldBe sixty
            }
            created.filterIsInstance<TransferAction.StartAttempt>().single().request
                .shouldBeInstanceOf<AttemptRequest.Create>().request shouldBe CreateRequest(
                ObjectTarget(photos, KEY, accelerate = true),
                "image/jpeg",
                mapOf("camera" to "X100"),
                kms
            )

            // And: S3's upload ID is saved and confirmed; once that write is done, the file is inspected before part
            // 1's slot is wanted (D47), and the grant sends all 101 bytes as part 1, accelerated, with none of the
            // headers
            val saved = machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
            describe(saved) shouldBe listOf("save waiting for UPLOAD_ID confirmed")
            saved.record().run {
                uploadId shouldBe "mpu-1"
                accelerate shouldBe true
                stallTimeout shouldBe sixty
            }
            machine.describe(TransferEvent.Saved(WriteReason.UPLOAD_ID)) shouldBe listOf("inspect")
            machine.describe(TransferEvent.Inspected(identity(101))) shouldBe listOf("want 1.1")
            val part = machine.transition(TransferEvent.SlotGranted(partTag(1)), context).single()
                .shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.UploadPart>()
            part.request shouldBe PartRequest(ObjectTarget(photos, KEY, accelerate = true), "mpu-1", 1, 101)
            (part.body as UploadBody.FileRegion).run {
                file shouldBe local
                start shouldBe 0
                endInclusive shouldBe 100
            }
        }

    @Test
    fun `the client's part size reaches the plan and the record`() = pumpTest {
        // Given: a machine whose threshold is 100 bytes and whose part size is 6 MiB, for a file of 12 MiB
        val size = 12 * MIB
        val machine = machine(request(threshold = 100, partSize = 6 * MIB))
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Inspected(identity(size)), context)

        // When: the key resolves, the upload is created, and its two parts are granted in turn
        val record = machine.transition(TransferEvent.Resolved(KEY), context).record()
        machine.transition(ended(1, AttemptOutcome.Created("mpu-1")), context)
        machine.transition(TransferEvent.Saved(WriteReason.UPLOAD_ID), context)
        machine.transition(TransferEvent.Inspected(identity(size)), context)
        val first = machine.transition(TransferEvent.SlotGranted(partTag(1)), context)
        machine.transition(TransferEvent.Inspected(identity(size)), context)
        val second = machine.transition(TransferEvent.SlotGranted(partTag(2)), context)

        // Then: the record has the part size, and the parts are the file's two halves of 6 MiB, each checked first
        record.partSize shouldBe 6 * MIB
        describe(first) shouldBe listOf("part 1.1", "inspect")
        describe(second) shouldBe listOf("part 2.1")
        listOf(first, second).map { actions ->
            val region = actions.filterIsInstance<TransferAction.StartAttempt>().single().request
                .shouldBeInstanceOf<AttemptRequest.UploadPart>().body as UploadBody.FileRegion
            region.start to region.endInclusive
        } shouldBe listOf(0L to 6 * MIB - 1, 6 * MIB to size - 1)
    }

    @Test
    fun `a pause while the file is inspected carries over, and the Create waits for the resume`() = pumpTest {
        // Given: a machine whose threshold is 100 bytes, paused while its file is inspected
        val machine = machine(request(threshold = 100))
        machine.transition(TransferEvent.Start, context)
        machine.describe(command(TransferCommand.PAUSE)).shouldBeEmpty()

        // When: the file of 101 bytes is found, and the key resolves
        val routed = machine.describe(TransferEvent.Inspected(identity(101)))
        val state = machine.progress.state
        val resolved = machine.describe(TransferEvent.Resolved(KEY))

        // Then: the multipart upload starts paused: its first record is paused, and no Create goes until the resume
        routed shouldBe listOf("resolve")
        state shouldBe S3TransferState.PAUSED
        resolved shouldBe listOf("save paused for KEY_RESOLVED")
        machine.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "create")
    }

    @Test
    fun `SSE never makes an upload multipart, so a small one is one PutObject with it, a large one's Create has it`() =
        pumpTest {
            // Given: machines with SSE-S3 whose threshold is 100 bytes, for files of 10 and of 101 bytes
            val small = machine(request(threshold = 100, sse = S3ServerSideEncryption.AES256))
            val large = machine(request(threshold = 100, sse = S3ServerSideEncryption.AES256))

            // When
            small.transition(TransferEvent.Start, context)
            small.transition(TransferEvent.Inspected(identity(10)), context)
            small.transition(TransferEvent.Resolved(KEY), context)
            val put = small.transition(TransferEvent.SlotGranted(tag(1)), context)
            large.transition(TransferEvent.Start, context)
            large.transition(TransferEvent.Inspected(identity(101)), context)
            val create = large.transition(TransferEvent.Resolved(KEY), context)

            // Then: the small file is one PutObject carrying SSE (D16); the large one's Create carries it
            put.filterIsInstance<TransferAction.StartAttempt>().single().request
                .shouldBeInstanceOf<AttemptRequest.Put>().request.sse shouldBe S3ServerSideEncryption.AES256
            create.filterIsInstance<TransferAction.StartAttempt>().single().request
                .shouldBeInstanceOf<AttemptRequest.Create>().request.sse shouldBe S3ServerSideEncryption.AES256
        }

    @Test
    fun `metadata over 2,048 bytes as sent, or a KMS key ID a header can't carry, fails either route first`() =
        pumpTest {
            // Given: S3 counts the metadata as sent, an RFC 2047 word at its encoded size (Swift's 90a848d4f), and the
            // KMS key ID rides a signed header (2ef9ea7c9); both routes send them as headers (D17). Each case has its
            // metadata and SSE, its text, and the value no text of it may hold; an empty key ID holds none
            val east = "東"
            val noMetadata = emptyMap<String, String>()
            val cases: List<Pair<Triple<Map<String, String>, S3ServerSideEncryption?, String>, String?>> = listOf(
                Triple(mapOf("description" to east.repeat(560)), null, "The metadata is 2263 bytes as it is sent") to
                    east,
                Triple(mapOf("note" to east.repeat(509)), null, "The metadata is 2052 bytes as it is sent") to east,
                Triple(noMetadata, S3ServerSideEncryption.awsKms("alias/my\u2019key"), "U+2019") to "alias/my",
                Triple(noMetadata, S3ServerSideEncryption.awsKms(""), "The KMS key ID is empty.") to null
            )

            cases.forEach { (case, secret) ->
                val (metadata, sse, text) = case
                listOf(101L, 10L).forEach { size ->
                    withClue("$text, $size bytes") {
                        // When: the file of each route is inspected
                        val machine = machine(request(threshold = 100, metadata = metadata, sse = sse))
                        machine.transition(TransferEvent.Start, context)
                        val actions = machine.transition(TransferEvent.Inspected(identity(size)), context)

                        // Then: it fails with validation before its key resolves, no text of it naming the value
                        describe(actions) shouldBe listOf("finish failed")
                        val error = actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>()
                        error.message.orEmpty() shouldContain text
                        secret?.let { value ->
                            listOf(error.message, error.recoverySuggestion, error.toString()).forEach {
                                it.orEmpty() shouldNotContain value
                            }
                        }
                    }
                }
            }

            // And: 2,048 bytes as sent go on, on both routes
            listOf(101L, 10L).forEach { size ->
                val machine = machine(request(threshold = 100, metadata = mapOf("note" to east.repeat(508))))
                machine.transition(TransferEvent.Start, context)
                machine.describe(TransferEvent.Inspected(identity(size))) shouldBe listOf("resolve")
            }
        }

    @Test
    fun `a multipart upload fails for metadata names equal but for case`() = pumpTest {
        // Given: Swift's metadata of c7588e4c4, two names a multipart upload's Create would send as one header, and
        // machines whose threshold is 100 bytes, without SSE and with SSE-S3, which Swift sends multipart at 10 bytes
        // too, but which never makes an upload multipart here (D16)
        val metadata = mapOf("Camera" to "X100", "camera" to "Z9")
        val encryptions = listOf("no SSE" to null, "SSE-S3" to S3ServerSideEncryption.AES256)

        encryptions.forEach { (label, sse) ->
            withClue(label) {
                // When: the file is inspected at 101 bytes, and at 10
                val multipart = machine(request(threshold = 100, metadata = metadata, sse = sse))
                multipart.transition(TransferEvent.Start, context)
                val actions = multipart.transition(TransferEvent.Inspected(identity(101)), context)
                val single = machine(request(threshold = 100, metadata = metadata, sse = sse))
                single.transition(TransferEvent.Start, context)
                val resolving = single.describe(TransferEvent.Inspected(identity(10)))

                // Then: the multipart upload finishes with validation before its key resolves, which says the names
                // differ only in case and names no metadata; the one PUT resolves its key
                describe(actions) shouldBe listOf("finish failed")
                multipart.phase shouldBe UploadMachine.Phase.Finished(S3TransferState.FAILED)
                val error = actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>()
                error.message shouldBe "Two metadata names differ only in case, and a multipart upload sends its " +
                    "metadata as headers, whose names ignore case, so it would send only one of them."
                error.recoverySuggestion shouldBe
                    "Use metadata names that differ in more than case: S3 stores them in lowercase."
                listOf(error.message, error.recoverySuggestion, error.toString()).forEach { text ->
                    listOf("amera", "X100", "Z9").forEach { text.orEmpty() shouldNotContain it }
                }
                resolving shouldBe listOf("resolve")
            }
        }
    }

    @Test
    fun `names equal but for case fail a multipart upload before its other header failures, as in Swift`() = pumpTest {
        // Given: Swift's names of c7588e4c4, whose multipart route checks each sorted name's case right after its
        // characters, so before a later name's, the content type, the KMS key ID and the size; each beside one more
        // header a request can't carry, the text that reports it given, and machines whose threshold is 100 bytes
        val pair = mapOf("Camera" to "X100", "camera" to "Z9")
        val cases: List<Pair<Triple<Map<String, String>, String, S3ServerSideEncryption?>, String>> = listOf(
            Triple(pair + ("lens;" to "35"), "image/jpeg", null) to "U+003B",
            Triple(pair, "image/jpég", null) to "The content type has the character U+00E9",
            Triple(pair, "image/jpeg", S3ServerSideEncryption.awsKms("")) to "The KMS key ID is empty.",
            // 2,049 bytes as one PutObject sends it, "note" dropped
            Triple(mapOf("note" to "y", "Note" to "x".repeat(2_045)), "image/jpeg", null) to
                "The metadata is 2049 bytes as it is sent"
        )

        cases.forEach { (headers, other) ->
            val (metadata, contentType, sse) = headers
            withClue(other) {
                // When: the file is inspected at 101 bytes, and at 10
                val errors = listOf(101L, 10L).map { size ->
                    val machine = machine(
                        request(threshold = 100, contentType = contentType, metadata = metadata, sse = sse)
                    )
                    machine.transition(TransferEvent.Start, context)
                    val actions = machine.transition(TransferEvent.Inspected(identity(size)), context)
                    describe(actions) shouldBe listOf("finish failed")
                    actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>()
                }

                // Then: the multipart upload fails for the names' case, as Swift's does; the one PUT, which refuses
                // no such names, for the other header
                errors[0].message shouldBe "Two metadata names differ only in case, and a multipart upload " +
                    "sends its metadata as headers, whose names ignore case, so it would send only one of them."
                errors[1].message.orEmpty() shouldContain other
            }
        }
    }

    @Test
    fun `a multipart upload reports the header failure Swift's loop meets first, its names sorted as Swift's are`() =
        pumpTest {
            // Given: Swift's names of c7588e4c4 beside a name Swift sorts between them, a Kelvin sign's, which sorts as
            // "K" by its NFC form, and beside an empty name, which Swift's loop passes; machines whose threshold is
            // 100 bytes
            val pair = mapOf("Camera" to "X100", "camera" to "Z9")
            fun failure(metadata: Map<String, String>, size: Long): AmplifyS3Exception {
                val machine = machine(request(threshold = 100, metadata = metadata))
                machine.transition(TransferEvent.Start, context)
                return machine.transition(TransferEvent.Inspected(identity(size)), context).error()
            }

            // When: the files are inspected at 101 bytes, and the one beside the empty name also at 10
            val kelvin = failure(pair + ("\u212Aelvin" to "1"), 101)
            val empty = failure(pair + ("" to "1"), 101)
            val emptyPut = failure(pair + ("" to "1"), 10)

            // Then: each fails as Swift's loop meets it: the Kelvin sign's character before "camera"'s case, and the
            // pair's case before the empty name, Android's own rule (PR 19), which fails only the one PUT, as it
            // refuses no names equal but for case
            kelvin.message shouldBe "A metadata name has the character U+212A, which a header name can't hold, " +
                "and metadata is sent as headers."
            empty.message shouldBe "Two metadata names differ only in case, and a multipart upload sends its " +
                "metadata as headers, whose names ignore case, so it would send only one of them."
            emptyPut.message shouldBe
                "A metadata name is empty, and metadata is sent as headers, whose names can't be empty."
        }

    @Test
    fun `a multipart upload gets every event, and its progress, deadline, stops and copies are its own`() = pumpTest {
        // Given: a machine with a 60 s stall timeout whose file of 101 bytes went to a multipart upload, part 1
        // running from 0 s
        val machine = multipartMachine(machine(request(threshold = 100), watchdog = StallWatchdog.of(sixty)))
        machine.transition(TransferEvent.SlotGranted(partTag(1)), context)

        // When / Then: it shows the part's bytes, and its deadline is the watchdog's, armed at the part's start
        machine.transition(TransferEvent.Progress(partTag(1), 40), at(5.0))
        machine.progress shouldBe S3TransferProgress(40, 101, S3TransferState.IN_PROGRESS)
        machine.deadline shouldBe nanos(55.0)
        machine.awaitsStop(partTag(1)) shouldBe false

        // And: a stop of the hold run is its multipart upload's too, which asks for nothing, its part running on (§5.9)
        machine.holdStopped().shouldBeEmpty()
        machine.progress shouldBe S3TransferProgress(40, 101, S3TransferState.IN_PROGRESS)

        // And: a pause stops the part, whose end it awaits for 30 s, its deadline then
        machine.describe(command(TransferCommand.PAUSE), at(10.0)) shouldBe
            listOf("save paused for PAUSED", "stop 1.1")
        machine.awaitsStop(partTag(1)) shouldBe true
        machine.deadline shouldBe nanos(40.0)

        // And: a copy that takes the stop as ended at 40 s no longer awaits it, while the machine still does
        val copy = machine.deepCopy() as UploadMachine
        copy.transition(TransferEvent.Due, at(40.0))
        copy.awaitsStop(partTag(1)) shouldBe false
        machine.awaitsStop(partTag(1)) shouldBe true
        copy.phase shouldBe UploadMachine.Phase.Multipart
    }

    @Test
    fun `a relative local file fails as the upload starts, inspecting nothing`() = pumpTest {
        // Given: a machine for a file with a relative path
        val machine = machine(request(local = File("photos/photo.jpg")))

        // When
        val actions = machine.transition(TransferEvent.Start, context)

        // Then: it fails with validation, naming no path, and inspects and saves nothing
        describe(actions) shouldBe listOf("finish failed")
        actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>().run {
            message shouldBe "The file to upload has a relative path."
            recoverySuggestion shouldBe
                "Pass a File with an absolute path, such as File(context.filesDir, \"photo.jpg\")."
        }
    }

    @Test
    fun `a file that fails its checks fails the upload, saving nothing`() = pumpTest {
        // Given: a machine inspecting its file
        val machine = machine()
        machine.transition(TransferEvent.Start, context)

        // When: the inspection finds nothing there
        val actions = machine.transition(TransferEvent.InspectFailed(UploadSourceErrors.missing()), context)

        // Then: the upload fails with the inspection's error, before any key
        describe(actions) shouldBe listOf("finish failed")
        actions.error().message shouldBe "The file to upload is missing."
        machine.progress shouldBe S3TransferProgress(0, null, S3TransferState.FAILED)
    }

    @Test
    fun `headers a request can't carry fail after the file's checks, before the size and the path`() = pumpTest {
        // Given: an upload whose metadata name holds a space, of a file larger than its threshold
        val machine = machine(request(threshold = 10, metadata = mapOf("camera model" to "X100")))
        machine.transition(TransferEvent.Start, context)

        // When: the file is inspected
        val actions = machine.transition(TransferEvent.Inspected(identity(100)), context)

        // Then: the header rule fails it with validation, naming the character, not the name; so does a content type
        // outside printable ASCII
        describe(actions) shouldBe listOf("finish failed")
        actions.error().shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
            "A metadata name has the character U+0020, which a header name can't hold, and metadata is sent as headers."
        val typed = machine(request(contentType = "image/jpég"))
        typed.transition(TransferEvent.Start, context)
        typed.transition(TransferEvent.Inspected(identity(100)), context).error()
            .shouldBeInstanceOf<AmplifyS3ValidationException>()
    }

    @Test
    fun `names that differ only in case and a padded value pass the header rules, and stay as given throughout`() =
        pumpTest {
            // Given: an upload of one PUT whose metadata has two names a header can't tell apart, which only a
            // multipart upload refuses (c7588e4c4), and a value with a space at either end, never refused, which the
            // machine passes on as given
            val metadata = mapOf("Author" to "Ana", "author" to "Bo", "draft" to " Draft ")
            val machine = machine(request(metadata = metadata))
            machine.transition(TransferEvent.Start, context)

            // When: its file is inspected, its key resolves, its slot is granted and S3 takes it
            val checked = machine.transition(TransferEvent.Inspected(identity(100)), context)
            val keyed = machine.transition(TransferEvent.Resolved(KEY), context)
            val sent = machine.transition(TransferEvent.SlotGranted(tag(1)), context)
            val done = machine.transition(ended(1, uploaded()), context)

            // Then: the header rules let it resolve its key; its PutObject carries the metadata as given, which the
            // transport sends by PR 19's rules, and its records and its value keep it as given, as Swift's items do
            describe(checked) shouldBe listOf("resolve")
            sent.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.Put>().request.metadata shouldBe metadata
            keyed.record().metadata shouldBe metadata
            done.record().resultMetadata shouldBe metadata
            val value = done.last().shouldBeInstanceOf<TransferAction.Finish>().outcome
                .shouldBeInstanceOf<Result.Success<TransferValue>>().data
            value.shouldBeInstanceOf<TransferValue.Upload>().result.item.metadata shouldBe metadata
        }

    @Test
    fun `a pause before the key is known is saved with it`() = pumpTest {
        // Given: a machine inspecting its file
        val machine = machine()
        machine.transition(TransferEvent.Start, context)

        // When: it is paused, and then its file is inspected and its key resolves
        val pause = machine.describe(command(TransferCommand.PAUSE))
        val state = machine.progress.state
        val inspected = machine.describe(TransferEvent.Inspected(identity(100)))
        val keyed = machine.describe(TransferEvent.Resolved(KEY))

        // Then: the pause asks for nothing and shows paused; the key still resolves, and the first record is saved
        // paused, with no slot wanted
        pause.shouldBeEmpty()
        state shouldBe S3TransferState.PAUSED
        inspected shouldBe listOf("resolve")
        keyed shouldBe listOf("save paused for KEY_RESOLVED")
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.PAUSED)
        machine.deadline.shouldBeNull()
    }

    @Test
    fun `a pause and a resume before the key is known let it start`() = pumpTest {
        // Given: machines paused and resumed while their file is inspected, and while their key resolves
        val inspecting = machine()
        inspecting.transition(TransferEvent.Start, context)
        inspecting.transition(command(TransferCommand.PAUSE), context)
        inspecting.describe(command(TransferCommand.RESUME)).shouldBeEmpty()
        val resolving = machine()
        resolving.transition(TransferEvent.Start, context)
        resolving.transition(TransferEvent.Inspected(identity(100)), context)
        resolving.transition(command(TransferCommand.PAUSE), context)
        resolving.describe(command(TransferCommand.RESUME)).shouldBeEmpty()

        // When / Then: each goes on as if never paused
        inspecting.describe(TransferEvent.Inspected(identity(100))) shouldBe listOf("resolve")
        listOf(inspecting, resolving).forEach { machine ->
            machine.describe(TransferEvent.Resolved(KEY)) shouldBe listOf("save waiting for KEY_RESOLVED", "want 1")
        }
    }

    @Test
    fun `a key that fails to resolve fails the upload, saving nothing`() = pumpTest {
        // Given: a machine whose key resolves
        val machine = machine()
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Inspected(identity(100)), context)
        val error = AmplifyS3ValidationException("The path is empty.", "Pass a path.")

        // When
        val actions = machine.transition(TransferEvent.ResolveFailed(error), context)

        // Then: it fails with the resolver's error, and no record was ever written
        describe(actions) shouldBe listOf("finish failed")
        actions.error() shouldBe error
    }

    // MARK: Pause and resume

    @Test
    fun `a pause stops the attempt, and the resume inspects the file again and sends it whole`() = pumpTest {
        // Given: a machine whose first attempt has sent 40 of 100 bytes
        val machine = runningMachine()
        machine.transition(progress(1, 40), context)

        // When: it is paused, its attempt ends interrupted, and it is resumed
        val pause = machine.describe(command(TransferCommand.PAUSE))
        val paused = machine.progress
        val interrupted = machine.describe(ended(1, AttemptOutcome.Interrupted, countable = false))
        val resume = machine.describe(command(TransferCommand.RESUME))
        val verified = machine.describe(TransferEvent.Inspected(identity(100)))
        val second = machine.transition(TransferEvent.SlotGranted(tag(2)), context)

        // Then: the pause stops the attempt and saves a paused record; the resume saves a waiting record, inspects the
        // file and wants a slot for attempt 2, which sends the whole file again
        pause shouldBe listOf("stop 1", "save paused for PAUSED")
        paused shouldBe S3TransferProgress(40, 100, S3TransferState.PAUSED)
        interrupted.shouldBeEmpty()
        resume shouldBe listOf("save waiting for RESUMED", "inspect")
        verified shouldBe listOf("want 2")
        val body = second.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
            .shouldBeInstanceOf<AttemptRequest.Put>().body.shouldBeInstanceOf<UploadBody.FileRegion>()
        body.start shouldBe 0
        body.endInclusive shouldBe 99

        // And: its count stays at 40 until the new attempt passes it (T9)
        machine.transition(progress(2, 10), context)
        machine.progress.transferredBytes shouldBe 40
        machine.transition(progress(2, 60), context)
        machine.progress.transferredBytes shouldBe 60
    }

    @Test
    fun `a stopped attempt's own 2xx completes the upload, and any other end of it changes nothing`() = pumpTest {
        // Given: two machines paused while their first attempt ran
        val failing = runningMachine()
        val answered = runningMachine()
        listOf(failing, answered).forEach { it.transition(command(TransferCommand.PAUSE), context) }

        // When: one stopped attempt ends with S3's 503, the other with its 2xx
        val failed = failing.describe(ended(1, unavailable(), countable = false))
        val completed = answered.describe(ended(1, uploaded()))

        // Then: the 503 changes nothing, and the upload stays paused; the 2xx completes the other, every byte counted
        // (T7)
        failed.shouldBeEmpty()
        failing.progress.state shouldBe S3TransferState.PAUSED
        completed shouldBe listOf("save completed for TERMINAL", "finish completed")
        answered.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
    }

    @Test
    fun `a stopped attempt's late 2xx completes the upload whatever attempt a resume has started since`() = pumpTest {
        // Given: machines paused while attempt 1 ran and resumed before it reported, with attempt 2 inspecting the
        // file, waiting for its slot, running, backing off after a 503, and paused again
        val phases: List<Triple<String, List<TransferEvent>, List<String>>> = listOf(
            Triple("inspecting", emptyList(), emptyList()),
            Triple("waiting for its slot", listOf(TransferEvent.Inspected(identity(100))), listOf("cancel 2")),
            Triple(
                "running",
                listOf(TransferEvent.Inspected(identity(100)), TransferEvent.SlotGranted(tag(2))),
                listOf("cancel 2")
            ),
            Triple(
                "backing off",
                listOf(
                    TransferEvent.Inspected(identity(100)),
                    TransferEvent.SlotGranted(tag(2)),
                    ended(2, unavailable())
                ),
                emptyList()
            ),
            Triple(
                "paused again",
                listOf(
                    TransferEvent.Inspected(identity(100)),
                    TransferEvent.SlotGranted(tag(2)),
                    command(TransferCommand.PAUSE)
                ),
                emptyList()
            )
        )
        phases.forEach { (phase, events, cancels) ->
            withClue(phase) {
                val machine = runningMachine()
                machine.transition(command(TransferCommand.PAUSE), context)
                machine.describe(command(TransferCommand.RESUME)) shouldBe listOf("save waiting for RESUMED", "inspect")
                events.forEach { machine.transition(it, context) }

                // When: attempt 1's 2xx arrives
                val actions = machine.transition(ended(1, uploaded("\"etag-1\"")), context)

                // Then: it cancels what attempt 2 still wants or runs and completes the upload with attempt 1's ETag,
                // every byte counted
                describe(actions) shouldBe cancels + listOf("save completed for TERMINAL", "finish completed")
                actions.record().resultETag shouldBe "\"etag-1\""
                machine.progress shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
            }
        }
    }

    @Test
    fun `a pause while waiting for a slot gives up the want, and one while backing off forgets the backoff`() =
        pumpTest {
            // Given: a machine whose first attempt waits for its slot, and one backing off after a 503
            val waiting = machine()
            waiting.transition(TransferEvent.Start, context)
            waiting.transition(TransferEvent.Inspected(identity(100)), context)
            waiting.transition(TransferEvent.Resolved(KEY), context)
            val backingOff = runningMachine()
            backingOff.transition(ended(1, unavailable()), context)
            backingOff.deadline shouldBe nanos(0.25)

            // When
            val withdrawn = waiting.describe(command(TransferCommand.PAUSE))
            val forgotten = backingOff.describe(command(TransferCommand.PAUSE))

            // Then: the want is given up, so its slot can't be granted; the backoff's deadline is gone; both save a
            // paused record, and a late grant of the given-up want starts nothing
            withdrawn shouldBe listOf("cancel 1", "save paused for PAUSED")
            forgotten shouldBe listOf("save paused for PAUSED")
            backingOff.deadline.shouldBeNull()
            waiting.describe(TransferEvent.SlotGranted(tag(1))).shouldBeEmpty()
            backingOff.describe(TransferEvent.Due, at(1.0)).shouldBeEmpty()
        }

    // MARK: The watchdog

    @Test
    fun `the watchdog is armed only while an attempt runs, and a stall fails the upload with transfer`() = pumpTest {
        // Given: a machine with a 60 s stall timeout
        val machine = machine(watchdog = StallWatchdog.of(sixty))
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Inspected(identity(100)), context)
        machine.transition(TransferEvent.Resolved(KEY), context)
        machine.deadline.shouldBeNull()

        // When / Then: from the slot's grant at 0 s it waits 50 s, the interval less its 10 s window; progress at
        // 10 s moves that to 60 s
        machine.transition(TransferEvent.SlotGranted(tag(1)), at(0.0))
        machine.deadline shouldBe nanos(50.0)
        machine.transition(progress(1, 10), at(10.0))
        machine.deadline shouldBe nanos(60.0)

        // And: none while paused, while the resume inspects the file, or while attempt 2 waits for its slot
        machine.transition(command(TransferCommand.PAUSE), at(20.0))
        machine.deadline.shouldBeNull()
        machine.transition(command(TransferCommand.RESUME), at(30.0))
        machine.deadline.shouldBeNull()
        machine.transition(TransferEvent.Inspected(identity(100)), at(30.0))
        machine.deadline.shouldBeNull()

        // And: attempt 2's grant at 100 s arms it for 150 s; its 503 at 120 s backs off until 120.25 s, whose Due
        // inspects the file again, with no deadline until attempt 3 runs at 200 s
        machine.transition(TransferEvent.SlotGranted(tag(2)), at(100.0))
        machine.deadline shouldBe nanos(150.0)
        machine.transition(ended(2, unavailable()), at(120.0))
        machine.deadline shouldBe nanos(120.25)
        machine.describe(TransferEvent.Due, at(120.25)) shouldBe listOf("inspect")
        machine.deadline.shouldBeNull()
        machine.describe(TransferEvent.Inspected(identity(100)), at(150.0)) shouldBe listOf("want 3")
        machine.deadline.shouldBeNull()
        machine.transition(TransferEvent.SlotGranted(tag(3)), at(200.0))
        machine.deadline shouldBe nanos(250.0)

        // And: at 250 s the window opens until 260 s, where the upload stalls: its attempt is cancelled, and it fails
        // with transfer, naming the timeout, with no cause
        machine.describe(TransferEvent.Due, at(250.0)).shouldBeEmpty()
        machine.deadline shouldBe nanos(260.0)
        val stalled = machine.transition(TransferEvent.Due, at(260.0))
        describe(stalled) shouldBe listOf("cancel 3", "save failed for TERMINAL", "finish failed")
        stalled.error().shouldBeInstanceOf<AmplifyS3TransferException>().run {
            message shouldBe "The upload made no progress for 60 seconds, so it was stopped."
            cause.shouldBeNull()
        }
        machine.deadline.shouldBeNull()
    }

    @Test
    fun `every progress report below the payload re-arms the watchdog, one whose count stood still included`() =
        pumpTest {
            // Given: a machine with a 30 s stall timeout whose attempt has sent 60 of its 100 bytes at 1 s, then
            // resends them from the first, as OkHttp resends a replayable body on a stale connection (gate 6.1)
            val machine = runningMachine(machine(watchdog = StallWatchdog.of(S3StallTimeout.Interval(30.seconds))))
            machine.transition(progress(1, 60), at(1.0))

            // When: the resend reports every 10 s for 60 s, the count standing at 60
            val deadlines = (1..6).map { step ->
                machine.transition(progress(1, 60), at(1.0 + 10 * step))
                machine.deadline
            }

            // Then: each report moved the deadline to 20 s after it, so the upload never stalled
            deadlines shouldBe (1..6).map { nanos(21.0 + 10 * it) }
            machine.progress shouldBe S3TransferProgress(60, 100, S3TransferState.IN_PROGRESS)
        }

    @Test
    fun `the watchdog stops once the body is sent`() = pumpTest {
        // Given: a machine with a 60 s stall timeout whose attempt runs from 0 s
        val machine = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))

        // When / Then: 40 of 100 bytes at 10 s move the deadline to 60 s, and all 100 at 20 s leave none: the engine's
        // socket timeouts bound the wait for S3's answer
        machine.transition(progress(1, 40), at(10.0))
        machine.deadline shouldBe nanos(60.0)
        machine.transition(progress(1, 100), at(20.0))
        machine.deadline.shouldBeNull()

        // And: a Due at 200 s asks nothing, and the upload still runs; the 2xx at 300 s completes it
        machine.describe(TransferEvent.Due, at(200.0)).shouldBeEmpty()
        machine.progress.state shouldBe S3TransferState.IN_PROGRESS
        machine.describe(ended(1, uploaded()), at(300.0)) shouldBe
            listOf("save completed for TERMINAL", "finish completed")

        // And: the attempt's own count decides, so once a resume holds the count at all 100 bytes (T9), attempt 2's
        // report of 40 at 40 s re-arms it, until 90 s
        val resumed = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
        resumed.transition(progress(1, 100), at(20.0))
        resumed.transition(command(TransferCommand.PAUSE), at(25.0))
        resumed.transition(command(TransferCommand.RESUME), at(25.0))
        resumed.transition(TransferEvent.Inspected(identity(100)), at(25.0))
        resumed.transition(TransferEvent.SlotGranted(tag(2)), at(30.0))
        resumed.transition(progress(2, 40), at(40.0))
        resumed.progress.transferredBytes shouldBe 100
        resumed.deadline shouldBe nanos(90.0)
    }

    @Test
    fun `an empty file's attempt is watched until it ends, since its body reports no progress`() = pumpTest {
        // Given: two machines with a 60 s stall timeout whose attempts of an empty file run from 0 s, with no progress
        // report, as the transport's counter posts no count of 0; as in Swift, where URLSession reports none either
        val answered = runningMachine(machine(watchdog = StallWatchdog.of(sixty)), size = 0)
        val unanswered = runningMachine(machine(watchdog = StallWatchdog.of(sixty)), size = 0)

        // When / Then: each keeps the deadline its grant set, 50 s, whose Due opens the window until 60 s
        listOf(answered, unanswered).forEach { machine ->
            machine.deadline shouldBe nanos(50.0)
            machine.describe(TransferEvent.Due, at(50.0)).shouldBeEmpty()
            machine.deadline shouldBe nanos(60.0)
        }

        // And: S3's 2xx at 55 s completes one, leaving no deadline; the other, with no answer by 60 s, stalls there,
        // its attempt cancelled
        answered.describe(ended(1, uploaded()), at(55.0)) shouldBe
            listOf("save completed for TERMINAL", "finish completed")
        answered.deadline.shouldBeNull()
        val stalled = unanswered.transition(TransferEvent.Due, at(60.0))
        describe(stalled) shouldBe listOf("cancel 1", "save failed for TERMINAL", "finish failed")
        stalled.error().shouldBeInstanceOf<AmplifyS3TransferException>()
    }

    // MARK: The run gate (gate 0c)

    @Test
    fun `the closed gate holds the PutObject's watchdog, and a reopening or a new network arms a full interval`() =
        pumpTest {
            // Given: a machine with a 60 s stall timeout whose attempt runs from 0 s, watched until 50 s
            val machine = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))

            // When / Then: the gate closes under its PutObject at 10 s, which holds the watchdog, with no deadline, so
            // 40 bytes at 20 s arm none
            machine.describe(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0)).shouldBeEmpty()
            machine.deadline.shouldBeNull()
            machine.transition(progress(1, 40), at(20.0))
            machine.deadline.shouldBeNull()

            // And: the gate opens again at 30 s, which arms a full interval, waiting until 80 s; the network's epoch
            // grows at 40 s, which arms another, until 90 s; the grant's grows at 45 s, which leaves it running
            machine.describe(TransferEvent.GateChanged(GateChange.OPENED), at(30.0)).shouldBeEmpty()
            machine.deadline shouldBe nanos(80.0)
            machine.describe(TransferEvent.GateChanged(GateChange.NETWORK_CHANGED), at(40.0)).shouldBeEmpty()
            machine.deadline shouldBe nanos(90.0)
            machine.describe(TransferEvent.GateChanged(GateChange.GRANT_CHANGED), at(45.0)).shouldBeEmpty()
            machine.deadline shouldBe nanos(90.0)

            // And: the attempt ran on throughout, and 60 bytes at 50 s re-arm the watchdog, until 100 s
            machine.progress shouldBe S3TransferProgress(40, 100, S3TransferState.IN_PROGRESS)
            machine.transition(progress(1, 60), at(50.0))
            machine.deadline shouldBe nanos(100.0)
        }

    @Test
    fun `a stall after the gate changed under an attempt cancels it, backs off uncounted, and the next starts clean`() =
        pumpTest {
            // Given: a machine with a 60 s stall timeout whose attempt runs from 0 s; the gate closes under it at 10 s
            // and opens again at 20 s, which arms its watchdog until 70 s
            val machine = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
            machine.transition(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0))
            machine.transition(TransferEvent.GateChanged(GateChange.OPENED), at(20.0))

            // When: no progress comes, so the window opens at 70 s and ends at 80 s
            machine.describe(TransferEvent.Due, at(70.0)).shouldBeEmpty()
            val stalled = machine.describe(TransferEvent.Due, at(80.0))

            // Then: the stall, of an attempt the gate changed under, is an uncounted interruption, not a failure
            // (§5.19): the attempt is cancelled, nothing is saved, and the upload waits out an uncounted backoff, three
            // quarters of 0.5 s, not a counted one's half
            stalled shouldBe listOf("cancel 1")
            machine.phase shouldBe UploadMachine.Phase.BackingOff(nanos(80.375))
            machine.progress.state shouldBe S3TransferState.WAITING

            // When: the backoff ends, so the file is inspected again and attempt 2 runs from 80.375 s; its 503 at 90 s
            machine.retry(2)
            machine.deadline shouldBe nanos(130.375)
            machine.transition(ended(2, unavailable()), at(90.0))

            // Then: the 503 backs off by 0.25 s, a first counted failure's: the stall spent nothing of the budget
            machine.deadline shouldBe nanos(90.25)

            // When: attempt 3 runs from 90.25 s with no change of the gate, and makes no progress for 60 s
            machine.retry(3)
            machine.describe(TransferEvent.Due, at(140.25)).shouldBeEmpty()
            val failed = machine.transition(TransferEvent.Due, at(150.25))

            // Then: it started clean, so its stall fails the upload with transfer
            describe(failed) shouldBe listOf("cancel 3", "save failed for TERMINAL", "finish failed")
            failed.error().shouldBeInstanceOf<AmplifyS3TransferException>()
        }

    @Test
    fun `once the body is sent a gate change arms nothing, a body sent behind the closed gate's hold included`() =
        pumpTest {
            // Given: two machines with a 60 s stall timeout whose attempts run from 0 s: one sent its 100 bytes at
            // 10 s; the other's gate closed at 10 s, and it sent them at 20 s, its watchdog held
            val sent = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
            sent.transition(progress(1, 100), at(10.0))
            val sentBehind = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
            sentBehind.transition(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0))
            sentBehind.transition(progress(1, 100), at(20.0))

            // When: at 30 s the gate closes, opens again, and the network's and the grant's epochs grow
            val changed = listOf(sent, sentBehind).map { machine ->
                GateChange.entries.flatMap { machine.transition(TransferEvent.GateChanged(it), at(30.0)) } to
                    machine.deadline
            }

            // Then: neither asked or armed anything: once an attempt's count reaches the payload, the engine's socket
            // timeouts, not the watchdog, bound the wait for S3's answer (§5.19). A Due at 200 s asks nothing, and S3's
            // 2xx at 300 s completes each
            changed shouldBe List(2) { emptyList<TransferAction>() to null }
            listOf(sent, sentBehind).forEach { machine ->
                machine.describe(TransferEvent.Due, at(200.0)).shouldBeEmpty()
                machine.describe(ended(1, uploaded()), at(300.0)) shouldBe
                    listOf("save completed for TERMINAL", "finish completed")
            }

            // And: an empty file's attempt, whose body reports no progress, follows the gate until it ends: a closure
            // at 10 s holds its watchdog, and the reopening at 20 s arms a full interval, until 70 s
            val empty = runningMachine(machine(watchdog = StallWatchdog.of(sixty)), size = 0)
            empty.transition(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0))
            empty.deadline.shouldBeNull()
            empty.transition(TransferEvent.GateChanged(GateChange.OPENED), at(20.0))
            empty.deadline shouldBe nanos(70.0)
        }

    @Test
    fun `a gate change while no attempt runs asks for nothing and moves no deadline`() = pumpTest {
        // Given: machines with a 60 s stall timeout waiting for a slot, backing off after S3's 503 until 1.25 s,
        // inspecting the file again once that backoff ended, and paused, their attempt stopped
        val waiting = machine(watchdog = StallWatchdog.of(sixty))
        waiting.transition(TransferEvent.Start, context)
        waiting.transition(TransferEvent.Inspected(identity(100)), context)
        waiting.transition(TransferEvent.Resolved(KEY), context)
        val backingOff = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
        backingOff.transition(ended(1, unavailable()), at(1.0))
        val verifying = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
        verifying.transition(ended(1, unavailable()), at(1.0))
        verifying.transition(TransferEvent.Due, at(1.25))
        val paused = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
        paused.transition(command(TransferCommand.PAUSE), at(1.0))
        val machines = listOf(waiting, backingOff, verifying, paused)
        val before = machines.map { it.phase to it.deadline }

        // When: the gate changes in every way at 2 s
        val actions = machines.flatMap { machine ->
            GateChange.entries.flatMap { machine.transition(TransferEvent.GateChanged(it), at(2.0)) }
        }

        // Then: none asks for anything, or moves its phase or deadline: only a running PutObject's watchdog follows the
        // gate
        actions.shouldBeEmpty()
        machines.map { it.phase to it.deadline } shouldBe before
        before.map { it.second } shouldBe listOf(null, nanos(1.25), null, null)
    }

    @Test
    fun `a block's cut starts the request again at once, inspecting the file first, and spends no budget`() = pumpTest {
        // Given: a machine whose first three attempts ended with 503s, three of the 1 + 3 attempts its budget counts,
        // and whose fourth runs
        val machine = runningMachine()
        (1..3).forEach { attempt ->
            machine.transition(ended(attempt, unavailable()), at(attempt.toDouble()))
            machine.retry(attempt + 1)
        }

        // When: the coordinator cuts its next five attempts short, the network having been blocked for 2 s, each
        // ending failed with the cut's interruption, not countable (§5.8 rule 2)
        val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())
        val retried = (4..8).map { attempt ->
            val asked = machine.describe(ended(attempt, cut, countable = false), at(10.0))
            val deadline = machine.deadline
            val wanted = machine.describe(TransferEvent.Inspected(identity(100)), at(10.0))
            machine.transition(TransferEvent.SlotGranted(tag(attempt + 1)), at(10.0))
            Triple(asked, deadline, wanted)
        }

        // Then: each inspected the file again at once, with no backoff, then wanted its slot, for the closed gate to
        // hold
        retried shouldBe (5..9).map { Triple(listOf("inspect"), null, listOf("want $it")) }

        // When: attempt 9 ends with S3's 503
        val last = machine.transition(ended(9, unavailable()), at(11.0))

        // Then: it is the budget's fourth counted failure, which fails the upload, as it would have with no cut
        describe(last) shouldBe listOf("save failed for TERMINAL", "finish failed")
        last.error().shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 503
    }

    @Test
    fun `a multipart upload gets the gate's changes, which hold its watchdog, and a stall after one sends again`() =
        pumpTest {
            // Given: a machine with a 60 s stall timeout whose file of 101 bytes went to a multipart upload, part 1
            // running from 0 s, watched until 50 s
            val machine = multipartMachine(machine(request(threshold = 100), watchdog = StallWatchdog.of(sixty)))
            machine.transition(TransferEvent.SlotGranted(partTag(1)), context)
            val armed = machine.deadline

            // When: the gate closes under the part at 10 s, and 40 bytes come at 20 s
            val closed = machine.describe(TransferEvent.GateChanged(GateChange.CLOSED), at(10.0))
            val held = machine.deadline
            machine.transition(TransferEvent.Progress(partTag(1), 40), at(20.0))

            // Then: the change reached the multipart upload, whose watchdog the closed gate holds, so the bytes arm none
            armed shouldBe nanos(50.0)
            closed.shouldBeEmpty()
            held.shouldBeNull()
            machine.deadline.shouldBeNull()

            // When: the gate opens again at 30 s, which arms a full interval, and nothing more comes
            machine.transition(TransferEvent.GateChanged(GateChange.OPENED), at(30.0))
            val reopened = machine.deadline
            val window = machine.describe(TransferEvent.Due, at(80.0))
            val stalled = machine.describe(TransferEvent.Due, at(90.0))

            // Then: the window opened at 80 s, and its end at 90 s, a stall of a part the gate changed under, is an
            // uncounted interruption, not the stall error: the part is cancelled, nothing is saved or aborted, and it
            // backs off three quarters of 0.5 s; then the file is inspected again, and the part wants its slot
            reopened shouldBe nanos(80.0)
            window.shouldBeEmpty()
            stalled shouldBe listOf("cancel 1.1")
            machine.progress.state shouldBe S3TransferState.WAITING
            machine.deadline shouldBe nanos(90.375)
            machine.describe(TransferEvent.Due, at(90.375)) shouldBe listOf("inspect")
            machine.describe(TransferEvent.Inspected(identity(101)), at(90.375)) shouldBe listOf("want 1.2")
        }

    // MARK: Attempts and retries

    @Test
    fun `events of an earlier attempt are ignored`() = pumpTest {
        // Given: a machine whose attempt 1 failed and whose attempt 2 waits for its slot
        val machine = runningMachine()
        machine.transition(ended(1, unavailable()), context)
        machine.transition(TransferEvent.Due, at(1.0))
        machine.transition(TransferEvent.Inspected(identity(100)), at(1.0))

        // When: attempt 1's grant comes while attempt 2 waits; then attempt 2 runs, at 30 of 100 bytes, and attempt
        // 1's grant, progress, failure and 2xx arrive (T5)
        val waitingStale = machine.transition(TransferEvent.SlotGranted(tag(1)), at(1.0))
        val waiting = machine.phase
        machine.transition(TransferEvent.SlotGranted(tag(2)), at(1.0))
        machine.transition(progress(2, 30), at(1.0))
        val stale = listOf(
            TransferEvent.SlotGranted(tag(1)),
            progress(1, 90),
            ended(1, unavailable()),
            ended(1, uploaded())
        ).flatMap { machine.transition(it, at(2.0)) }

        // Then: none changes it, the stale grant starting nothing while attempt 2 waits; only attempt 2's 2xx
        // completes it
        waitingStale.shouldBeEmpty()
        waiting shouldBe UploadMachine.Phase.WaitingForSlot(tag(2))
        stale.shouldBeEmpty()
        machine.progress shouldBe S3TransferProgress(30, 100, S3TransferState.IN_PROGRESS)
        machine.describe(ended(2, uploaded()), at(2.0)) shouldBe
            listOf("save completed for TERMINAL", "finish completed")
    }

    @Test
    fun `a failed attempt is retried as the policy says, and its last counted failure fails the upload`() = pumpTest {
        // Given: a machine whose first attempt runs
        val machine = runningMachine()

        // When: four attempts each end with S3's 503, each retried once its backoff is due
        val decisions = (1..4).map { attempt ->
            val actions = machine.transition(ended(attempt, unavailable()), at(attempt.toDouble()))
            val deadline = machine.deadline
            if (attempt < 4) machine.retry(attempt + 1)
            actions to deadline
        }

        // Then: the first three back off by half of 0.5, 1 and 2 s, and the fourth fails with the policy's error, S3's
        // 503 kept
        decisions.take(3).map { it.second } shouldBe listOf(nanos(1.25), nanos(2.5), nanos(4.0))
        decisions.take(3).forEach { it.first.shouldBeEmpty() }
        val last = decisions[3].first
        describe(last) shouldBe listOf("save failed for TERMINAL", "finish failed")
        last.error().shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 503
        machine.progress.state shouldBe S3TransferState.FAILED
    }

    @Test
    fun `a resume starts the retry count again`() = pumpTest {
        // Given: a machine whose first three attempts ended with 503s, whose fourth runs
        val machine = runningMachine()
        (1..3).forEach { attempt ->
            machine.transition(ended(attempt, unavailable()), at(attempt.toDouble()))
            machine.retry(attempt + 1)
        }

        // When: it is paused and resumed, and attempt 5 ends with a 503
        machine.transition(command(TransferCommand.PAUSE), at(5.0))
        machine.transition(command(TransferCommand.RESUME), at(5.0))
        machine.transition(TransferEvent.Inspected(identity(100)), at(5.0))
        machine.transition(TransferEvent.SlotGranted(tag(5)), at(5.0))
        val actions = machine.describe(ended(5, unavailable()), at(6.0))

        // Then: it is retried as a first failure is, after 0.25 s
        actions.shouldBeEmpty()
        machine.deadline shouldBe nanos(6.25)
    }

    @Test
    fun `a failure with no response from an attempt that wasn't countable never spends the budget`() = pumpTest {
        // Given: a machine whose first attempt runs
        val machine = runningMachine()
        val timedOut = AttemptOutcome.Failed(socketTimeout())

        // When: five attempts each time out with no response while not countable (G2), each retried once its backoff
        // is due, and then the sixth gets S3's 503
        val backoffs = (1..5).map { attempt ->
            val now = attempt * 10.0
            val actions = machine.transition(ended(attempt, timedOut, countable = false), at(now))
            val backoff = Triple(actions, checkNotNull(machine.deadline) - nanos(now), machine.progress.state)
            machine.retry(attempt + 1)
            backoff
        }
        machine.transition(ended(6, unavailable()), at(100.0))

        // Then: each backed off by equal jitter, three quarters of a doubling bound, waiting, and none failed it; the
        // 503 is then retried as a first counted failure is, after 0.25 s
        backoffs.map { it.second } shouldBe listOf(0.375, 0.75, 1.5, 3.0, 6.0).map { nanos(it) }
        backoffs.forEach { (actions, _, state) ->
            actions.shouldBeEmpty()
            state shouldBe S3TransferState.WAITING
        }
        machine.deadline shouldBe nanos(100.25)
    }

    @Test
    fun `progress never decreases, and an attempt counts no more than its body`() = pumpTest {
        // Given: a machine whose attempt runs
        val machine = runningMachine()

        // When: its counts come at 40, then 20, then 150, past the 100-byte body
        val counts = listOf(40L, 20L, 150L).map { bytes ->
            machine.transition(progress(1, bytes), context)
            machine.progress.transferredBytes
        }

        // Then: 40, 40, then 100, clamped to the body (T9)
        counts shouldBe listOf(40L, 40L, 100L)
        machine.progress.totalBytes shouldBe 100
    }

    @Test
    fun `the state is waiting until an attempt runs, and while it waits for a slot or a retry`() = pumpTest {
        // Given: a machine
        val machine = machine()

        // When: it goes from its start to a backoff
        val states = listOf(
            TransferEvent.Start,
            TransferEvent.Inspected(identity(100)),
            TransferEvent.Resolved(KEY),
            TransferEvent.SlotGranted(tag(1)),
            ended(1, unavailable())
        ).map { event ->
            machine.transition(event, context)
            machine.progress.state
        }

        // Then: waiting, waiting, waiting, in progress while the attempt runs, then waiting again
        states shouldBe listOf(
            S3TransferState.WAITING,
            S3TransferState.WAITING,
            S3TransferState.WAITING,
            S3TransferState.IN_PROGRESS,
            S3TransferState.WAITING
        )
    }

    @Test
    fun `an attempt after the first inspects the file first, after a resume, a backoff and a retry at once`() =
        pumpTest {
            // Given: machines whose first attempt runs
            val resumed = runningMachine()
            val retried = runningMachine()
            val skewed = runningMachine()

            // When: one is paused and resumed; one backs off after a timeout with no response and is due; one gets
            // S3's clock skew, which the policy retries at once
            resumed.transition(command(TransferCommand.PAUSE), context)
            val resume = resumed.describe(command(TransferCommand.RESUME))
            retried.transition(ended(1, AttemptOutcome.Failed(socketTimeout())), context)
            val due = retried.describe(TransferEvent.Due, at(1.0))
            val skew = skewed.describe(ended(1, AttemptOutcome.Failed(s3Failure(403, "RequestTimeTooSkewed"))))

            // Then: each inspects the file before it wants a slot, with no deadline meanwhile, and the inspection
            // starts attempt 2
            resume shouldBe listOf("save waiting for RESUMED", "inspect")
            due shouldBe listOf("inspect")
            skew shouldBe listOf("inspect")
            listOf(resumed, retried, skewed).forEach { machine ->
                machine.phase shouldBe UploadMachine.Phase.Verifying
                machine.deadline.shouldBeNull()
                machine.describe(TransferEvent.Inspected(identity(100))) shouldBe listOf("want 2")
            }
        }

    @Test
    fun `a file changed before an attempt after the first fails the upload with localFile`() = pumpTest {
        // Given: a machine whose rule, given the stored identity, the one found and the file, finds them different
        val asked = mutableListOf<Triple<SourceIdentity, SourceIdentity, File>>()
        val machine = runningMachine(
            machine(sameFile = { stored, now, file -> false.also { asked += Triple(stored, now, file) } })
        )
        machine.transition(command(TransferCommand.PAUSE), context)
        machine.transition(command(TransferCommand.RESUME), context)

        // When: the inspection before attempt 2 finds the file rewritten
        val rewritten = identity(100, mtimeNs = 2_000)
        val actions = machine.transition(TransferEvent.Inspected(rewritten), context)

        // Then: the upload fails with localFile, saving a failed record, and sends nothing
        describe(actions) shouldBe listOf("save failed for TERMINAL", "finish failed")
        actions.error().shouldBeInstanceOf<AmplifyS3LocalFileException>().run {
            message shouldBe "The file to upload changed after the upload started."
            recoverySuggestion shouldBe "Start the upload again once nothing is writing to the file."
        }
        asked shouldBe listOf(Triple(identity(100), rewritten, local))
        actions.record().lastError shouldBe StoredError.of(UploadSourceErrors.changed())
    }

    @Test
    fun `a file that can't be inspected before an attempt after the first fails the upload`() = pumpTest {
        // Given: a machine whose backoff is due, inspecting its file again
        val machine = runningMachine()
        machine.transition(ended(1, unavailable()), context)
        machine.transition(TransferEvent.Due, at(1.0))

        // When: the inspection finds a directory there
        val actions = machine.transition(TransferEvent.InspectFailed(UploadSourceErrors.directory()), at(1.0))

        // Then: the upload fails with the inspection's error
        describe(actions) shouldBe listOf("save failed for TERMINAL", "finish failed")
        actions.error().message shouldBe "The file to upload is a directory, which can't be uploaded."
    }

    @Test
    fun `a pause or a cancel while the file is inspected again`() = pumpTest {
        // Given: two machines inspecting their file again after a backoff
        val paused = runningMachine()
        val cancelled = runningMachine()
        listOf(paused, cancelled).forEach { machine ->
            machine.transition(ended(1, unavailable()), context)
            machine.transition(TransferEvent.Due, at(1.0))
        }

        // When: one is paused, then its inspection's answer comes, and a failed one; then it is resumed; the other is
        // cancelled
        val pause = paused.describe(command(TransferCommand.PAUSE))
        val late = listOf(
            TransferEvent.Inspected(identity(100)),
            TransferEvent.InspectFailed(UploadSourceErrors.missing())
        ).flatMap { paused.transition(it, context) }
        val state = paused.progress.state
        val resume = paused.describe(command(TransferCommand.RESUME))
        val cancel = cancelled.describe(command(TransferCommand.CANCEL))

        // Then: the pause saves a paused record, and the late answers start nothing; the resume asks for a new
        // inspection; the cancel ends the other upload
        pause shouldBe listOf("save paused for PAUSED")
        late.shouldBeEmpty()
        state shouldBe S3TransferState.PAUSED
        resume shouldBe listOf("save waiting for RESUMED", "inspect")
        cancel shouldBe listOf("save cancelled for TERMINAL", "finish cancelled")
    }

    @Test
    fun `an inspection asked before a pause and a resume decides the resumed attempt`() = pumpTest {
        // Given: two machines inspecting their file again after a backoff, then paused and resumed before the
        // inspection came, so each asks for a second one
        val unchanged = runningMachine()
        val unreadable = runningMachine()
        listOf(unchanged, unreadable).forEach { machine ->
            machine.transition(ended(1, unavailable()), context)
            machine.transition(TransferEvent.Due, at(1.0))
            machine.transition(command(TransferCommand.PAUSE), at(1.0))
            machine.describe(command(TransferCommand.RESUME), at(1.0)) shouldBe
                listOf("save waiting for RESUMED", "inspect")
        }
        val error = UploadSourceErrors.unreadable()

        // When: for one, the first answer finds the file as it was and the second finds it with a new mtime; for the
        // other, the first can't read the file and the second finds it as it was
        val first = unchanged.describe(TransferEvent.Inspected(identity(100)), at(1.0))
        val second = unchanged.describe(TransferEvent.Inspected(identity(100, mtimeNs = 2_000)), at(1.0))
        val failed = unreadable.transition(TransferEvent.InspectFailed(error), at(1.0))
        val afterFailure = unreadable.describe(TransferEvent.Inspected(identity(100)), at(1.0))

        // Then: as in Swift, the first answer decides while the upload verifies, though it was asked before the pause:
        // it starts one's attempt 2, and fails the other with the inspection's error; neither second answer asks
        // anything
        first shouldBe listOf("want 2")
        second.shouldBeEmpty()
        unchanged.phase shouldBe UploadMachine.Phase.WaitingForSlot(tag(2))
        describe(failed) shouldBe listOf("save failed for TERMINAL", "finish failed")
        failed.error() shouldBe error
        afterFailure.shouldBeEmpty()
    }

    @Test
    fun `a cancel ends the upload cancelled in every phase, cancelling the attempt that wants or runs`() = pumpTest {
        // Given: machines in each phase before the end, but inspecting again, which an earlier test cancels
        val phases: List<Triple<String, List<TransferEvent>, List<String>>> = listOf(
            Triple("inspecting", emptyList(), listOf("finish cancelled")),
            Triple("resolving", listOf(TransferEvent.Inspected(identity(100))), listOf("finish cancelled")),
            Triple(
                "waiting for a slot",
                listOf(TransferEvent.Inspected(identity(100)), TransferEvent.Resolved(KEY)),
                listOf("cancel 1", "save cancelled for TERMINAL", "finish cancelled")
            ),
            Triple(
                "running",
                listOf(
                    TransferEvent.Inspected(identity(100)),
                    TransferEvent.Resolved(KEY),
                    TransferEvent.SlotGranted(tag(1))
                ),
                listOf("cancel 1", "save cancelled for TERMINAL", "finish cancelled")
            ),
            Triple(
                "backing off",
                listOf(
                    TransferEvent.Inspected(identity(100)),
                    TransferEvent.Resolved(KEY),
                    TransferEvent.SlotGranted(tag(1)),
                    ended(1, unavailable())
                ),
                listOf("save cancelled for TERMINAL", "finish cancelled")
            ),
            Triple(
                "paused",
                listOf(
                    TransferEvent.Inspected(identity(100)),
                    TransferEvent.Resolved(KEY),
                    TransferEvent.SlotGranted(tag(1)),
                    command(TransferCommand.PAUSE)
                ),
                listOf("save cancelled for TERMINAL", "finish cancelled")
            )
        )
        phases.forEach { (phase, events, expected) ->
            withClue(phase) {
                val machine = machine()
                machine.transition(TransferEvent.Start, context)
                events.forEach { machine.transition(it, context) }

                // When
                val actions = machine.transition(command(TransferCommand.CANCEL), context)

                // Then: the upload's cancelled error, after its record once the key is known
                describe(actions) shouldBe expected
                actions.error().shouldBeInstanceOf<AmplifyS3CancelledException>().run {
                    message shouldBe "The upload was cancelled."
                    recoverySuggestion shouldBe "Start the upload again."
                }
                machine.progress.state shouldBe S3TransferState.CANCELLED
            }
        }
    }

    @Test
    fun `startup cleanup's verdict ends the upload with its error`() = pumpTest {
        // Given: a machine whose attempt runs
        val machine = runningMachine()
        val stale = AmplifyS3TransferException("The transfer is stale.", "Start it again.")

        // When
        val actions = machine.transition(TransferEvent.Fail(stale), context)

        // Then: its attempt is cancelled and it fails with that error
        describe(actions) shouldBe listOf("cancel 1", "save failed for TERMINAL", "finish failed")
        actions.error() shouldBe stale
    }

    @Test
    fun `an attempt that ends with another request's answer fails, and one ended from outside counts as transient`() =
        pumpTest {
            // Given: two machines whose attempt runs
            val answered = runningMachine()
            val interrupted = runningMachine()

            // When: one's attempt comes back with a part's ETag; the other's four attempts each end interrupted though
            // never stopped, each retried once its backoff is due
            val other = answered.transition(ended(1, AttemptOutcome.UploadPart("\"part\"")), context)
            val ends = (1..4).map { attempt ->
                val actions = interrupted.transition(
                    ended(attempt, AttemptOutcome.Interrupted, countable = false),
                    at(attempt.toDouble())
                )
                val deadline = interrupted.deadline
                if (attempt < 4) interrupted.retry(attempt + 1)
                actions to deadline
            }

            // Then: the first fails with unknown; the second's are foreign cancellations, which the policy counts as
            // transient failures whatever their countable flag (§5.5): three backoffs by half of 0.5, 1 and 2 s, then
            // the mapper's unknown error for an upload
            describe(other) shouldBe listOf("save failed for TERMINAL", "finish failed")
            other.error().message shouldBe "The upload's request came back with another request's answer."
            ends.take(3).map { it.second } shouldBe listOf(nanos(1.25), nanos(2.5), nanos(4.0))
            ends.take(3).forEach { it.first.shouldBeEmpty() }
            ends[3].first.error().shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
                "The client could not upload the file."
        }

    // MARK: The hold

    @Test
    fun `a stop of the hold run asks for nothing in any phase, as a single PutObject has nothing to checkpoint`() =
        pumpTest {
            // Given: machines with a 60 s stall timeout in every phase: not started, inspecting its file, resolving its
            // key, waiting for a slot, running at 40 bytes, backing off, inspecting it again, paused and finished
            fun watched() = machine(watchdog = StallWatchdog.of(sixty))
            fun started() = watched().also { it.transition(TransferEvent.Start, context) }
            fun inspected() = started().also { it.transition(TransferEvent.Inspected(identity(100)), context) }
            fun failedOnce() = runningMachine(watched()).also { it.transition(ended(1, unavailable()), at(5.0)) }
            val running = runningMachine(watched()).also { it.transition(progress(1, 40), at(5.0)) }
            val machines = listOf(
                watched(),
                started(),
                inspected(),
                inspected().also { it.transition(TransferEvent.Resolved(KEY), context) },
                running,
                failedOnce(),
                failedOnce().also { it.transition(TransferEvent.Due, at(6.0)) },
                runningMachine(watched()).also { it.transition(command(TransferCommand.PAUSE), context) },
                runningMachine(watched()).also { it.transition(command(TransferCommand.CANCEL), context) }
            )
            val before = machines.map { Triple(it.phase, it.progress, it.deadline) }

            // When: WorkManager stops the hold run that kept the process (§5.9)
            val actions = machines.map { it.holdStopped() }

            // Then: none asks for a checkpoint, a record or anything else, and none changes, since its record holds
            // what a relaunch needs; the running attempt runs on, still watched from its last report
            actions.forEach { it.shouldBeEmpty() }
            machines.map { Triple(it.phase, it.progress, it.deadline) } shouldBe before
            before.map { it.first::class.simpleName } shouldBe listOf(
                "Idle",
                "Inspecting",
                "Resolving",
                "WaitingForSlot",
                "Running",
                "BackingOff",
                "Verifying",
                "Paused",
                "Finished"
            )
            running.deadline shouldBe nanos(55.0)
        }

    // MARK: Records and the machine's contract

    @Test
    fun `its records hold what a relaunch needs`() = pumpTest {
        // Given: an accelerated upload with SSE-KMS and a key, its own stall timeout and metadata, whose file has a known
        // identity
        val sse = S3ServerSideEncryption.awsKms("alias/uploads")
        val machine = machine(
            request(sse = sse, stallTimeout = sixty, metadata = mapOf("caption" to "Café"), accelerate = true)
        )
        val found = identity(100)
        machine.transition(TransferEvent.Start, context)
        machine.transition(TransferEvent.Inspected(found), context)

        // When: its key resolves, it is paused while running, and it completes
        val first = machine.transition(TransferEvent.Resolved(KEY), context).record()
        machine.transition(TransferEvent.SlotGranted(tag(1)), context)
        val paused = machine.transition(command(TransferCommand.PAUSE), context).record()
        val completed = machine.transition(ended(1, uploaded("\"etag\"", "version-1")), context).record()

        // Then: every record is an uploadFile of the key from the file, with the file's identity, the content type,
        // the metadata, SSE, acceleration and the upload's own stall timeout, no part size or upload ID; the state is
        // waiting, paused, then completed with the object
        listOf(first, paused, completed).forEach { record ->
            record.id shouldBe id
            record.kind shouldBe TransferKind.UPLOAD_FILE
            record.key shouldBe KEY
            record.localPath shouldBe local
            record.sourceSize shouldBe found.size
            record.sourceMtimeNs shouldBe found.mtimeNs
            record.sourceCtimeNs shouldBe found.ctimeNs
            record.sourceInode shouldBe found.inode
            record.sourceDevice shouldBe found.device
            record.totalBytes shouldBe 100
            record.contentType shouldBe "image/jpeg"
            record.metadata shouldBe mapOf("caption" to "Café")
            record.sse shouldBe StoredSse("aws:kms", "alias/uploads")
            record.accelerate shouldBe true
            record.stallTimeout shouldBe sixty
            record.partSize.shouldBeNull()
            record.uploadId.shouldBeNull()
        }
        listOf(first, paused, completed).map { it.status } shouldBe
            listOf(TransferStatus.WAITING, TransferStatus.PAUSED, TransferStatus.COMPLETED)
        first.resultETag.shouldBeNull()
        completed.resultETag shouldBe "\"etag\""
        completed.resultVersionId shouldBe "version-1"
        completed.resultSize shouldBe 100
        completed.resultContentType shouldBe "image/jpeg"
        completed.resultMetadata shouldBe mapOf("caption" to "Café")
        completed.lastError.shouldBeNull()
    }

    @Test
    fun `a failed upload's record keeps its error`() = pumpTest {
        // Given: a machine whose attempt runs
        val machine = runningMachine()

        // When: S3 answers 403
        val actions = machine.transition(ended(1, AttemptOutcome.Failed(s3Failure(403, "AccessDenied"))), context)

        // Then: the failed record keeps the error's kind, texts, status and code
        val error = actions.error()
        actions.record().lastError shouldBe StoredError.of(error)
        actions.record().lastError?.status shouldBe 403
        actions.record().lastError?.code shouldBe "AccessDenied"
    }

    @Test
    fun `a finished machine absorbs every event`() = pumpTest {
        // Given: a cancelled machine
        val machine = runningMachine()
        machine.transition(command(TransferCommand.CANCEL), context)
        val finished = machine.progress
        val response = ObjectResponse(200, null, null, null, null, null, null, emptyMap())

        // When: every event comes (T2)
        val events = listOf(
            TransferEvent.Start,
            command(TransferCommand.RESUME),
            command(TransferCommand.PAUSE),
            command(TransferCommand.CANCEL),
            TransferEvent.Bound(testContext()),
            TransferEvent.Resolved(KEY),
            TransferEvent.ResolveFailed(AmplifyS3ValidationException("No.", "No.")),
            TransferEvent.Inspected(identity(100)),
            TransferEvent.InspectFailed(UploadSourceErrors.missing()),
            TransferEvent.DestinationChecked,
            TransferEvent.DestinationFailed(UploadSourceErrors.missing()),
            TransferEvent.SpaceChecked(10),
            TransferEvent.Staged(local),
            TransferEvent.StageFailed(UploadSourceErrors.missing()),
            TransferEvent.StageSkipped,
            TransferEvent.SlotGranted(tag(1)),
            TransferEvent.AttemptStarted(tag(1), response),
            progress(1, 50),
            ended(1, uploaded()),
            TransferEvent.Checkpointed(tag(1), 10),
            TransferEvent.CheckpointFailed(tag(1), UploadSourceErrors.missing()),
            TransferEvent.Moved(10),
            TransferEvent.MoveFailed(UploadSourceErrors.missing()),
            TransferEvent.PartialDeleted(local),
            TransferEvent.Saved(WriteReason.UPLOAD_ID),
            TransferEvent.GateChanged(GateChange.OPENED),
            TransferEvent.Due,
            TransferEvent.Fail(AmplifyS3ServiceException("No.", "No."))
        )
        val actions = events.flatMap { machine.transition(it, at(100.0)) }

        // Then: none asks for anything, and its progress stays cancelled
        actions.shouldBeEmpty()
        machine.progress shouldBe finished
        finished.state shouldBe S3TransferState.CANCELLED
        machine.deadline.shouldBeNull()
    }

    @Test
    fun `events only other kinds of transfer are given change nothing while an upload runs`() = pumpTest {
        // Given: a machine whose first attempt runs
        val machine = runningMachine()
        val before = machine.progress

        // When: events of downloads, uploadData and multipart uploads come
        val actions = listOf(
            TransferEvent.DestinationChecked,
            TransferEvent.SpaceChecked(10),
            TransferEvent.StageSkipped,
            TransferEvent.Checkpointed(tag(1), 10),
            TransferEvent.Moved(10),
            TransferEvent.Saved(WriteReason.UPLOAD_ID)
        ).flatMap { machine.transition(it, context) }

        // Then
        actions.shouldBeEmpty()
        machine.progress shouldBe before
        machine.phase shouldBe UploadMachine.Phase.Running(tag(1))
    }

    @Test
    fun `a deep copy shares no state`() = pumpTest {
        // Given: a machine with a stall timeout whose attempt runs, and two copies of it
        val machine = runningMachine(machine(watchdog = StallWatchdog.of(sixty)))
        val copy = machine.deepCopy() as UploadMachine
        val failing = machine.deepCopy() as UploadMachine

        // When: one copy is sent progress, paused and resumed, and the other's attempt gets S3's 503
        copy.transition(progress(1, 50), at(5.0))
        copy.transition(command(TransferCommand.PAUSE), at(5.0))
        copy.transition(command(TransferCommand.RESUME), at(5.0))
        failing.transition(ended(1, unavailable()), at(5.0))

        // Then: the machine still runs attempt 1 at 0 bytes, its watchdog armed from 0 s
        machine.phase shouldBe UploadMachine.Phase.Running(tag(1))
        machine.progress shouldBe S3TransferProgress(0, 100, S3TransferState.IN_PROGRESS)
        machine.deadline shouldBe nanos(50.0)
        copy.phase shouldBe UploadMachine.Phase.Verifying

        // And: its own 503 at 10 s backs off by 0.25 s, a first failure's, so the copy's spent none of its budget; and
        // attempt 1's 2xx then changes nothing, since only the copy stopped that attempt
        machine.transition(ended(1, unavailable()), at(10.0))
        machine.deadline shouldBe nanos(10.25)
        machine.transition(ended(1, uploaded()), at(10.0)).shouldBeEmpty()
    }

    @Test
    fun `a request's text names no file, path, key or metadata`() {
        // Given: a request whose file and path name an identity ID, with a caption in its metadata
        val upload = UploadRequest(
            id = id,
            path = S3Path.fromString("private/us-east-1:abcd/photo.jpg"),
            local = File("/data/user/0/com.example/files/us-east-1:abcd/photo.jpg"),
            scope = photos,
            accelerate = false,
            contentType = "image/jpeg",
            metadata = mapOf("caption" to "secret-value"),
            sse = null,
            stallTimeout = null,
            multipartUploadThreshold = 1_000,
            multipartUploadPartSize = PART_SIZE
        )

        // When
        val text = upload.toString()

        // Then: it names the transfer, and none of them (D25)
        text shouldContain id.value
        listOf("us-east-1:abcd", "photo.jpg", "caption", "secret-value").forEach { text shouldNotContain it }
    }

    @Test
    fun `every member runs only on its coordinator's pump`() {
        // Given: a machine, called from a test thread that isn't a pump
        val machine = machine()

        // When / Then: each member refuses
        shouldThrow<IllegalStateException> { machine.transition(TransferEvent.Start, context) }
        shouldThrow<IllegalStateException> { machine.phase }
        shouldThrow<IllegalStateException> { machine.progress }
        shouldThrow<IllegalStateException> { machine.deadline }
        shouldThrow<IllegalStateException> { machine.deepCopy() }
        shouldThrow<IllegalStateException> { machine.ownedFile }
        shouldThrow<IllegalStateException> { machine.wantsStaging }
        shouldThrow<IllegalStateException> { machine.holdStopped() }
        shouldThrow<IllegalStateException> { machine.awaitsStop(tag(1)) }
    }

    private companion object {
        const val KEY = "public/photo.jpg"
        const val MIB = 1_024L * 1_024
        const val PART_SIZE = 5 * MIB

        // A regular file, mode 0100644.
        const val REGULAR_FILE = 0x81A4
    }
}
