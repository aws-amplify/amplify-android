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
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFileErrors
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.wholeObject
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.IOException
import kotlin.random.Random
import org.junit.Test

/**
 * The download machine with a local file (§5.15): its records and when they are written, the first one before any
 * request, its checkpoints, a hold's stop's among them, of a block's cut's bytes too, and their failures, the local
 * file's checks, the free space, the move and an end's order, a partial found short, the gate changes it ignores in
 * every phase (§5.19), and a rebuild from a record, pinned or not, ranged or accelerated, and of a `moving` one, whose
 * repair is part of its move (§5.22). Engine and client tests run it end to end.
 */
class DownloadFileMachineTest {
    private val local = File("/data/user/0/com.example/files/video.mp4")

    // Drives one file download by hand, at [now] on the monotonic clock, accelerated if [accelerate].
    private inner class Driver(
        range: S3ByteRange? = null,
        val local: File = this@DownloadFileMachineTest.local,
        val id: TransferId = TransferId.random(),
        machine: DownloadMachine? = null,
        accelerate: Boolean = false
    ) {
        val destination = DownloadDestination.of(local, id)
        val machine: DownloadMachine = machine ?: DownloadMachine.toFile(
            id,
            S3Path.fromString("public/video.mp4"),
            photos,
            accelerate,
            range,
            local,
            destination
        )
        var now = 0L

        // The last attempt the machine started, as the effect gets it.
        var started: AttemptRequest.Get? = null

        val partial: File
            get() = destination.partial

        fun step(event: TransferEvent): List<TransferAction> =
            this.machine.transition(event, MachineContext(now, 0, RetryPolicy(Random(1))))

        fun tag(attempt: Int) = AttemptTag(id, 0, attempt)

        val progress: S3TransferProgress
            get() = this.machine.progress

        // Started, its key known, its local file checked and its first record saved: its first attempt waits for its
        // slot.
        fun checked() {
            step(TransferEvent.Start)
            step(TransferEvent.Resolved("public/video.mp4"))
            step(TransferEvent.DestinationChecked)
            step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        }

        // Granted attempt [attempt]'s slot: the GetObject it sends.
        fun grant(attempt: Int): GetRequest {
            val get = step(TransferEvent.SlotGranted(tag(attempt))).single()
                .shouldBeInstanceOf<TransferAction.StartAttempt>().request.shouldBeInstanceOf<AttemptRequest.Get>()
            started = get
            return get.request
        }

        // Its first attempt took [response], free space to spare, and [bytes] of its body.
        fun running(response: ObjectResponse, bytes: Long) = apply {
            checked()
            grant(1)
            step(TransferEvent.AttemptStarted(tag(1), response))
            step(TransferEvent.SpaceChecked(Long.MAX_VALUE))
            step(TransferEvent.Progress(tag(1), bytes))
        }

        // Tells the machine of every gate change, as the coordinator does while an attempt is in flight (§5.8), then
        // gives it [next]: each change must ask for nothing and leave what it shows and its deadline as they were,
        // and [next] must be answered as a copy that heard none of them answers it. Returns what [next] returned.
        fun afterGateChanges(next: TransferEvent): List<TransferAction> {
            val copy = this.machine.deepCopy()
            val before = progress to this.machine.deadline
            val changed = GateChange.entries.flatMap { step(TransferEvent.GateChanged(it)) }
            val after = progress to this.machine.deadline
            val answered = step(next)
            withClue("the gate changes before $next") {
                changed.shouldBeEmpty()
                after shouldBe before
                answered shouldBe copy.transition(next, MachineContext(now, 0, RetryPolicy(Random(1))))
            }
            return answered
        }
    }

    private fun get(response: ObjectResponse, bytes: Long) = AttemptOutcome.Get(GetOutcome(response, bytes))

    private val pause = TransferEvent.Command(TransferCommand.PAUSE)
    private val resume = TransferEvent.Command(TransferCommand.RESUME)
    private val cancel = TransferEvent.Command(TransferCommand.CANCEL)

    private fun List<TransferAction>.persisted(): List<TransferAction.Persist> =
        filterIsInstance<TransferAction.Persist>()

    private fun List<TransferAction>.finish(): TransferAction.Finish =
        filterIsInstance<TransferAction.Finish>().single()

    @Test
    fun `its record is written once its key is known, then at each pause, checkpoint, resume, move and its end`() {
        // Given: a download of a 1,000-byte object into the local file
        val driver = Driver()
        val actions = mutableListOf<TransferAction>()

        // When: it starts, resolves its key, checks its local file, has its first record saved, runs to 400 bytes, is
        // paused, reports, is checkpointed, resumed, gets the rest, is made durable, saved as moving, renamed and ends
        actions += driver.step(TransferEvent.Start)
        val atKey = driver.step(TransferEvent.Resolved("public/video.mp4"))
        actions += atKey
        actions += driver.step(TransferEvent.DestinationChecked)
        actions += driver.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        driver.grant(1)
        actions += driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        actions += driver.step(TransferEvent.Progress(driver.tag(1), 400))
        val atPause = driver.step(pause)
        actions += atPause
        val atReport = driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        actions += atReport
        actions += driver.step(TransferEvent.Checkpointed(driver.tag(2), 400))
        actions += driver.step(resume)
        val resumed = driver.grant(3)
        actions += driver.step(TransferEvent.AttemptStarted(driver.tag(3), partialObject(400, 999, 1_000)))
        actions += driver.step(TransferEvent.Progress(driver.tag(3), 600))
        val atEnd = driver.step(
            TransferEvent.AttemptEnded(driver.tag(3), get(partialObject(400, 999, 1_000), 600), true)
        )
        actions += atEnd
        val atDurable = driver.step(TransferEvent.Checkpointed(driver.tag(3), 1_000))
        actions += atDurable
        val atSaved = driver.step(TransferEvent.Saved(WriteReason.MOVING))
        actions += atSaved
        actions += driver.step(TransferEvent.Moved(1_000))

        // Then: the first record waits for the key, before the local file's check; the pause is saved at once, then
        // again with its checkpoint; the resume asks for the rest with If-Match; the body's end is made durable, saved
        // as moving with a confirmation, renamed once that is done, and the result saved before the finish (T3)
        atKey shouldBe listOf(atKey[0], TransferAction.CheckDestination(local))
        atPause shouldBe listOf(TransferAction.StopAttempt(driver.tag(1)), atPause[1])
        atReport shouldBe listOf(TransferAction.Checkpoint(driver.tag(2), driver.destination.sink, 400))
        resumed.range shouldBe S3ByteRange.From(400)
        resumed.ifMatch shouldBe ETAG_1
        atEnd shouldBe listOf(TransferAction.Checkpoint(driver.tag(3), driver.destination.sink, 1_000))
        atDurable.persisted().single().confirm shouldBe true
        atSaved shouldBe listOf(TransferAction.Move(driver.partial, local))
        val writes = actions.persisted()
        writes.map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe listOf(
            Triple(WriteReason.KEY_RESOLVED, TransferStatus.WAITING, 0L),
            Triple(WriteReason.PAUSED, TransferStatus.PAUSED, 0L),
            Triple(WriteReason.CHECKPOINT, TransferStatus.PAUSED, 400L),
            Triple(WriteReason.RESUMED, TransferStatus.WAITING, 400L),
            Triple(WriteReason.MOVING, TransferStatus.MOVING, 1_000L),
            Triple(WriteReason.TERMINAL, TransferStatus.COMPLETED, 1_000L)
        )
        writes.map { it.record.pinnedETag } shouldBe listOf(null, ETAG_1, ETAG_1, ETAG_1, ETAG_1, ETAG_1)
        writes.forEach { write ->
            write.record.id shouldBe driver.id
            write.record.kind shouldBe TransferKind.DOWNLOAD_FILE
            write.record.key shouldBe "public/video.mp4"
            write.record.localPath shouldBe local
            write.record.partialName shouldBe driver.partial.name
            write.record.range.shouldBeNull()
        }
        writes.last().record.resultETag shouldBe ETAG_1
        writes.last().record.resultSize shouldBe 1_000
        actions.last() shouldBe TransferAction.Finish(
            Result.Success(
                TransferValue.Download(S3DownloadResult(S3Item("public/video.mp4", 1_000, eTag = ETAG_1), local))
            )
        )
        driver.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `its partial file is beside the local file, named for it and the transfer, its extension last`() {
        // Given: a transfer, and local files with an extension, with two dots, with none, with a name the partial's
        // would take past 255 bytes, and with an extension that would too
        val id = TransferId("0f8fad5b-d9cb-469f-a165-70867728950e")
        val locals = listOf(
            File("/data/files/photo.jpg"),
            File("/data/files/backup.tar.gz"),
            File("/data/files/README"),
            File("/data/files/" + "é".repeat(103) + ".jpg"),
            File("/data/files/a." + "b".repeat(210))
        )

        // When
        val names = locals.map { DownloadDestination.of(it, id).partial }

        // Then: `.<stem>.amplify-s3-<id>.<extension>` in the same directory, so the media store reads the partial as
        // the file's own type, as a shared media folder needs; `.part` with no extension; past 255 bytes,
        // `.amplify-s3-<id>.<extension>`, then `.amplify-s3-<id>.part` (§5.15)
        val tag = "amplify-s3-0f8fad5b-d9cb-469f-a165-70867728950e"
        names shouldBe listOf(
            File("/data/files/.photo.$tag.jpg"),
            File("/data/files/.backup.tar.$tag.gz"),
            File("/data/files/.README.$tag.part"),
            File("/data/files/.$tag.jpg"),
            File("/data/files/.$tag.part")
        )
        DownloadDestination.partialName(File("/x/" + "a".repeat(201)), id).toByteArray().size shouldBe 255
        DownloadDestination.partialName(File("/x/" + "a".repeat(202)), id) shouldBe ".$tag.part"
        // With an extension the first name holds up to a 206-byte local name, so the first fallback starts at 207
        // (spike S13, 1d)
        DownloadDestination.partialName(File("/x/" + "a".repeat(202) + ".jpg"), id) shouldBe
            "." + "a".repeat(202) + ".$tag.jpg"
        DownloadDestination.partialName(File("/x/" + "a".repeat(202) + ".jpg"), id).toByteArray().size shouldBe 255
        DownloadDestination.partialName(File("/x/" + "a".repeat(203) + ".jpg"), id) shouldBe ".$tag.jpg"
    }

    @Test
    fun `a later generation's partial name follows the ID with its number, its extension still last`() {
        // Given: a transfer, and local files with an extension, with none, with a name its first partial's just holds,
        // and with an extension that its first fallback can't hold
        val id = TransferId("0f8fad5b-d9cb-469f-a165-70867728950e")
        val tag = "amplify-s3-0f8fad5b-d9cb-469f-a165-70867728950e"
        val longest = "a".repeat(202) + ".jpg"

        // When / Then: `-<n>` after the ID, with the same fallbacks, which the 2 bytes of `-1` reach sooner
        DownloadDestination.partialName(File("/x/photo.jpg"), id, 1) shouldBe ".photo.$tag-1.jpg"
        DownloadDestination.partialName(File("/x/README"), id, 12) shouldBe ".README.$tag-12.part"
        DownloadDestination.partialName(File("/x/$longest"), id, 0) shouldBe ".${longest.dropLast(4)}.$tag.jpg"
        DownloadDestination.partialName(File("/x/$longest"), id, 1) shouldBe ".$tag-1.jpg"
        DownloadDestination.partialName(File("/x/a." + "b".repeat(210)), id, 3) shouldBe ".$tag-3.part"
    }

    @Test
    fun `a relative local file fails at the start, after an invalid range and before the path resolves`() {
        // Given: a relative local file, and one with an invalid range too
        val relative = Driver(local = File("photos/video.mp4"))
        val both = Driver(S3ByteRange.Closed(5, 1), local = File("photos/video.mp4"))

        // When
        val failed = relative.step(TransferEvent.Start)
        val range = both.step(TransferEvent.Start)

        // Then: the relative path is validation, with nothing resolved, checked or written; the range comes first
        val error = failed.single().shouldBeInstanceOf<TransferAction.Finish>().outcome
            .shouldBeInstanceOf<Result.Failure<*>>().error.shouldBeInstanceOf<AmplifyS3ValidationException>()
        error.message shouldBe "The local file to download to has a relative path."
        error.recoverySuggestion shouldBe
            "Pass a File with an absolute path, such as File(context.filesDir, \"photo.jpg\")."
        range.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3Exception>().message shouldBe
            "bytesRange ends at byte 1, before its first byte, 5."
        relative.progress.state shouldBe FAILED
    }

    @Test
    fun `a local file that fails its checks ends the download before any request, with its error`() {
        // Given: a download whose key is known and whose local file is being checked
        val driver = Driver()
        driver.step(TransferEvent.Start)
        driver.step(TransferEvent.Resolved("public/video.mp4"))
        val stateWhileChecking = driver.progress.state

        // When: the check finds no directory
        val actions = driver.step(TransferEvent.DestinationFailed(DownloadFileErrors.missingDirectory()))

        // Then: no attempt and no partial to delete: its terminal record, failed, then its finish with the error
        stateWhileChecking shouldBe WAITING
        actions.persisted().single().record.status shouldBe TransferStatus.FAILED
        actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3Exception>().message shouldBe
            "The local file's directory does not exist."
        actions.filterIsInstance<TransferAction.DeletePartial>().shouldBeEmpty()
        driver.progress.state shouldBe FAILED
    }

    @Test
    fun `a pause while its key resolves or its local file is checked is kept, and saved paused once it can be`() {
        // Given: one download paused while its key resolves, another while its local file is checked
        val resolving = Driver()
        resolving.step(TransferEvent.Start)
        val checking = Driver()
        checking.step(TransferEvent.Start)
        checking.step(TransferEvent.Resolved("public/video.mp4"))
        checking.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))

        // When: each is paused; then the first's key comes, and the second's check passes; then each is resumed
        val pausedResolving = resolving.step(pause)
        val keyed = resolving.step(TransferEvent.Resolved("public/video.mp4"))
        val pausedChecking = checking.step(pause)
        val checked = checking.step(TransferEvent.DestinationChecked)
        val stateOnceChecked = checking.progress.state
        val resumedFirst = resolving.step(resume)
        val resumedSecond = checking.step(resume)

        // Then: nothing is written before the key; the first record says paused, and its check waits for the resume;
        // the second is saved paused at the pause, stays paused once checked, and wants its slot at its resume
        pausedResolving.shouldBeEmpty()
        keyed.persisted().map { it.reason to it.record.status } shouldBe
            listOf(WriteReason.KEY_RESOLVED to TransferStatus.PAUSED)
        keyed.filterIsInstance<TransferAction.CheckDestination>().shouldBeEmpty()
        resumedFirst.persisted().single().reason shouldBe WriteReason.RESUMED
        resumedFirst.last() shouldBe TransferAction.CheckDestination(local)
        pausedChecking.persisted().map { it.reason to it.record.status } shouldBe
            listOf(WriteReason.PAUSED to TransferStatus.PAUSED)
        checked.shouldBeEmpty()
        stateOnceChecked shouldBe PAUSED
        resumedSecond.last() shouldBe TransferAction.WantSlot(checking.tag(1))
    }

    @Test
    fun `a resume while its local file is checked is saved waiting, and the check then wants the first slot`() {
        // Given: a download paused while its local file is checked, its first record saved
        val driver = Driver()
        driver.step(TransferEvent.Start)
        driver.step(TransferEvent.Resolved("public/video.mp4"))
        driver.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        val paused = driver.step(pause)

        // When: it is resumed before the check reports, then the check passes
        val resumed = driver.step(resume)
        val checked = driver.step(TransferEvent.DestinationChecked)

        // Then: saved paused, then waiting, as the handle shows it (Swift parity); the check wants the first slot
        paused.persisted().map { it.reason to it.record.status } shouldBe
            listOf(WriteReason.PAUSED to TransferStatus.PAUSED)
        resumed.persisted().map { it.reason to it.record.status } shouldBe
            listOf(WriteReason.RESUMED to TransferStatus.WAITING)
        checked shouldBe listOf(TransferAction.WantSlot(driver.tag(1)))
    }

    @Test
    fun `its first attempt waits until its first record is saved and its local file checked, in either order`() {
        // Given: four downloads whose keys are known, their first records being written and their local files checked
        val drivers = List(4) { Driver() }
        val atKeys = drivers.map { driver ->
            driver.step(TransferEvent.Start)
            driver.step(TransferEvent.Resolved("public/video.mp4"))
        }
        val (checkedFirst, savedFirst, paused, cancelled) = drivers

        // When: the first's check passes before its record is saved, the second's after; the third is paused once
        // checked, then saved and resumed; the fourth is cancelled once checked, before its record is saved
        val checkBeforeSave = checkedFirst.step(TransferEvent.DestinationChecked)
        val stateWhileSaving = checkedFirst.progress.state
        val saveAfterCheck = checkedFirst.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        val saveBeforeCheck = savedFirst.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        val checkAfterSave = savedFirst.step(TransferEvent.DestinationChecked)
        paused.step(TransferEvent.DestinationChecked)
        val pausedWhileSaving = paused.step(pause)
        val savedWhilePaused = paused.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        val resumed = paused.step(resume)
        cancelled.step(TransferEvent.DestinationChecked)
        val cancelledWhileSaving = cancelled.step(cancel)

        // Then: the first record asks to be confirmed, and the check runs beside its write; no slot is wanted until
        // both are in, so no partial is ever made that no record names (§5.22); a pause or cancel meanwhile is as
        // anywhere before the first attempt
        atKeys.forEach { actions ->
            actions.persisted().map { it.reason to it.confirm } shouldBe listOf(WriteReason.KEY_RESOLVED to true)
            actions.last() shouldBe TransferAction.CheckDestination(local)
        }
        checkBeforeSave.shouldBeEmpty()
        stateWhileSaving shouldBe WAITING
        saveAfterCheck shouldBe listOf(TransferAction.WantSlot(checkedFirst.tag(1)))
        saveBeforeCheck.shouldBeEmpty()
        checkAfterSave shouldBe listOf(TransferAction.WantSlot(savedFirst.tag(1)))
        pausedWhileSaving.persisted().single().record.status shouldBe TransferStatus.PAUSED
        savedWhilePaused.shouldBeEmpty()
        resumed.persisted().single().reason shouldBe WriteReason.RESUMED
        resumed.last() shouldBe TransferAction.WantSlot(paused.tag(1))
        cancelledWhileSaving.filterIsInstance<TransferAction.DeletePartial>().shouldBeEmpty()
        cancelledWhileSaving.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
    }

    @Test
    fun `a running download is checkpointed once 8 MiB more are in, one at a time, the one wanted meanwhile after`() {
        // Given: a download of a 40 MiB object that has its response
        val mib = 1024L * 1024
        val driver = Driver().running(wholeObject(40 * mib), 0)

        // When: its bytes pass 8 MiB, then 12, while that checkpoint runs; it reports; they pass 17 MiB, then 26, while
        // that one runs; and it reports
        val at8 = driver.step(TransferEvent.Progress(driver.tag(1), 8 * mib))
        val at12 = driver.step(TransferEvent.Progress(driver.tag(1), 12 * mib))
        val first = driver.step(TransferEvent.Checkpointed(driver.tag(2), 8 * mib))
        val at17 = driver.step(TransferEvent.Progress(driver.tag(1), 17 * mib))
        val at26 = driver.step(TransferEvent.Progress(driver.tag(1), 26 * mib))
        val second = driver.step(TransferEvent.Checkpointed(driver.tag(3), 17 * mib))

        // Then: one checkpoint of 8 MiB, its bytes saved, in progress; at 12 MiB none, as one runs and 12 isn't 8 more
        // than 8; at 17 MiB the next, and the one wanted at 26 MiB once it is saved
        at8 shouldBe listOf(TransferAction.Checkpoint(driver.tag(2), driver.destination.sink, 8 * mib))
        at12.shouldBeEmpty()
        first.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.IN_PROGRESS, 8 * mib))
        first.filterIsInstance<TransferAction.Checkpoint>().shouldBeEmpty()
        at17 shouldBe listOf(TransferAction.Checkpoint(driver.tag(3), driver.destination.sink, 17 * mib))
        at26.shouldBeEmpty()
        second.persisted().single().record.bytesTransferred shouldBe 17 * mib
        second.filterIsInstance<TransferAction.Checkpoint>() shouldBe
            listOf(TransferAction.Checkpoint(driver.tag(4), driver.destination.sink, 26 * mib))
    }

    @Test
    fun `a hold's stop checkpoints what a running, waiting or backing-off download kept past its last checkpoint`() {
        // Given: three downloads of a 1,000-byte object with 400 bytes kept: one running, one waiting for its slot
        // after a skewed clock's failure, and one backing off from S3's 500
        val running = Driver().running(wholeObject(1_000), 400)
        val waiting = Driver().running(wholeObject(1_000), 400)
        val skewed = AttemptOutcome.Failed(s3Failure(403, "RequestTimeTooSkewed"))
        waiting.step(TransferEvent.AttemptEnded(waiting.tag(1), skewed, true))
        val backingOff = Driver().running(wholeObject(1_000), 400)
        val unavailable = AttemptOutcome.Failed(s3Failure(500, "InternalError"))
        backingOff.step(TransferEvent.AttemptEnded(backingOff.tag(1), unavailable, true))
        val drivers = listOf(running, waiting, backingOff)
        val tags = listOf(running.tag(2), waiting.tag(3), backingOff.tag(2))

        // When: WorkManager stops the hold run, each checkpoint reports, and it stops a run again
        val stopped = drivers.map { it.machine.holdStopped() }
        val reports = drivers.zip(tags) { driver, tag -> driver.step(TransferEvent.Checkpointed(tag, 400)) }
        val again = drivers.map { it.machine.holdStopped() }

        // Then: each checkpointed its 400 bytes at once, though not 8 MiB, and saved them as it shows them, stopping
        // nothing (§5.9, §5.11); with nothing more kept, the second stop checkpoints nothing
        stopped shouldBe drivers.zip(tags) { driver, tag ->
            listOf(TransferAction.Checkpoint(tag, driver.destination.sink, 400))
        }
        reports.map { actions ->
            actions.map { action ->
                val write = action.shouldBeInstanceOf<TransferAction.Persist>()
                Triple(write.reason, write.record.status, write.record.bytesTransferred)
            }
        } shouldBe listOf(
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.IN_PROGRESS, 400L)),
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.WAITING, 400L)),
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.WAITING, 400L))
        )
        reports.flatten().persisted().forEach { it.record.pinnedETag shouldBe ETAG_1 }
        again.forEach { it.shouldBeEmpty() }
        running.progress.state shouldBe IN_PROGRESS
    }

    @Test
    fun `a hold's stop while a checkpoint runs checkpoints the bytes kept by then, once that one has reported`() {
        // Given: a download of a 40 MiB object checkpointing its first 8 MiB, with 9 MiB in
        val mib = 1024L * 1024
        val driver = Driver().running(wholeObject(40 * mib), 0)
        driver.step(TransferEvent.Progress(driver.tag(1), 8 * mib))
        driver.step(TransferEvent.Progress(driver.tag(1), 9 * mib))

        // When: WorkManager stops the hold run, that checkpoint reports, and then the next
        val stopped = driver.machine.holdStopped()
        val first = driver.step(TransferEvent.Checkpointed(driver.tag(2), 8 * mib))
        val second = driver.step(TransferEvent.Checkpointed(driver.tag(3), 9 * mib))

        // Then: one checkpoint at a time: the stop's waits for the first, saved at 8 MiB, then checkpoints the 9 MiB
        // kept, only 1 MiB past it, and is saved too
        stopped.shouldBeEmpty()
        first.persisted().single().record.bytesTransferred shouldBe 8 * mib
        first.filterIsInstance<TransferAction.Checkpoint>() shouldBe
            listOf(TransferAction.Checkpoint(driver.tag(3), driver.destination.sink, 9 * mib))
        second.filterIsInstance<TransferAction.Checkpoint>().shouldBeEmpty()
        second.persisted().map { it.reason to it.record.bytesTransferred } shouldBe
            listOf(WriteReason.CHECKPOINT to 9 * mib)
    }

    @Test
    fun `a hold's stop asks nothing of downloads paused, finishing, moving, unpinned or unsent, nor of downloadData`() {
        // Given: downloads of a 1,000-byte object: one paused at 400 bytes, its checkpoint saved; one whose body is in,
        // its move's fsync running; one saved as moving, its rename running; one with 400 bytes of a response with no
        // ETag; one whose local file is being checked; and a downloadData with 400 bytes in
        val paused = Driver().running(wholeObject(1_000), 400)
        paused.step(pause)
        paused.step(TransferEvent.AttemptEnded(paused.tag(1), AttemptOutcome.Interrupted, false))
        paused.step(TransferEvent.Checkpointed(paused.tag(2), 400))
        val finishing = Driver().running(wholeObject(1_000), 1_000)
        finishing.step(TransferEvent.AttemptEnded(finishing.tag(1), get(wholeObject(1_000), 1_000), true))
        val moving = Driver().running(wholeObject(1_000), 1_000)
        moving.step(TransferEvent.AttemptEnded(moving.tag(1), get(wholeObject(1_000), 1_000), true))
        moving.step(TransferEvent.Checkpointed(moving.tag(1), 1_000))
        moving.step(TransferEvent.Saved(WriteReason.MOVING))
        val unpinned = Driver().running(wholeObject(1_000, eTag = null), 400)
        val checking = Driver()
        checking.step(TransferEvent.Start)
        checking.step(TransferEvent.Resolved("public/video.mp4"))
        val dataId = TransferId.random()
        val data = DownloadMachine(dataId, S3Path.fromString("public/video.mp4"), photos, false, null)
        val context = MachineContext(0, 0, RetryPolicy(Random(1)))
        listOf(
            TransferEvent.Start,
            TransferEvent.Resolved("public/video.mp4"),
            TransferEvent.SlotGranted(AttemptTag(dataId, 0, 1)),
            TransferEvent.AttemptStarted(AttemptTag(dataId, 0, 1), wholeObject(1_000)),
            TransferEvent.Progress(AttemptTag(dataId, 0, 1), 400)
        ).forEach { data.transition(it, context) }

        // When
        val stopped = listOf(paused, finishing, moving, unpinned, checking).map { it.machine.holdStopped() } +
            listOf(data.holdStopped())

        // Then: nothing: the paused bytes are saved, the moving ones made durable by the move, unpinned ones can't be
        // resumed, none were sent yet, and an array is never persisted (D48)
        stopped.forEach { it.shouldBeEmpty() }
        data.progress shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
    }

    @Test
    fun `a block's cut keeps what its attempt wrote, which a hold's stop saves, before the cut reports or after`() {
        // Given: two downloads of a 1,000-byte object with 400 bytes in, pinned, whose attempts the coordinator cuts
        // short, the network having been blocked for 2 s: a machine hears of a cut only at its attempt's end, failed
        // with the cut's interruption, not countable (§5.8 rule 2)
        val stoppedFirst = Driver().running(wholeObject(1_000), 400)
        val cutFirst = Driver().running(wholeObject(1_000), 400)
        val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())

        // When: WorkManager stops the hold run while the first's cut attempt still reads, as a body read runs on to its
        // read timeout (spike S10); its checkpoint reports, the cut attempt ends, and the hold run is stopped again
        val atStop = stoppedFirst.machine.holdStopped()
        val saved = stoppedFirst.step(TransferEvent.Checkpointed(stoppedFirst.tag(2), 400))
        val afterCut = stoppedFirst.step(TransferEvent.AttemptEnded(stoppedFirst.tag(1), cut, countable = false))
        val again = stoppedFirst.machine.holdStopped()

        // And: the second's cut attempt ends first, then the hold run is stopped, and its checkpoint reports
        val cutEnded = cutFirst.step(TransferEvent.AttemptEnded(cutFirst.tag(1), cut, countable = false))
        val shownAfterCut = cutFirst.progress
        val afterStop = cutFirst.machine.holdStopped()
        val savedAfter = cutFirst.step(TransferEvent.Checkpointed(cutFirst.tag(3), 400))

        // Then: the first's stop checkpointed the 400 bytes its cut attempt kept, saved in progress as its machine
        // shows them; the cut then wanted the slot again at once, with no backoff and no write, its 400 bytes kept, so
        // the second stop asks nothing. The second's cut wanted its slot at once, waiting with its 400 bytes, which the
        // stop then checkpointed and saved waiting; both saved pinned (§5.9, §5.11)
        atStop shouldBe listOf(TransferAction.Checkpoint(stoppedFirst.tag(2), stoppedFirst.destination.sink, 400))
        saved.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.IN_PROGRESS, 400L))
        afterCut shouldBe listOf(TransferAction.WantSlot(stoppedFirst.tag(3)))
        stoppedFirst.machine.deadline.shouldBeNull()
        again.shouldBeEmpty()
        cutEnded shouldBe listOf(TransferAction.WantSlot(cutFirst.tag(2)))
        shownAfterCut shouldBe S3TransferProgress(400, 1_000, WAITING)
        afterStop shouldBe listOf(TransferAction.Checkpoint(cutFirst.tag(3), cutFirst.destination.sink, 400))
        savedAfter.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.WAITING, 400L))
        (saved + savedAfter).persisted().forEach { it.record.pinnedETag shouldBe ETAG_1 }

        // When: the block ends and each is granted its slot; the first's attempt takes its 206 and 300 more bytes, and
        // is cut short too; the hold run is stopped again, and the first is granted its slot once more
        val requests = listOf(stoppedFirst.grant(3), cutFirst.grant(2))
        stoppedFirst.step(TransferEvent.AttemptStarted(stoppedFirst.tag(3), partialObject(400, 999, 1_000)))
        stoppedFirst.step(TransferEvent.Progress(stoppedFirst.tag(3), 300))
        val secondCut = stoppedFirst.step(TransferEvent.AttemptEnded(stoppedFirst.tag(3), cut, countable = false))
        val secondStop = stoppedFirst.machine.holdStopped()
        val last = stoppedFirst.grant(4)

        // Then: each asked for the bytes after the 400 kept, with If-Match on the pin, from a partial its effect cuts
        // to them first, so nothing a cut attempt wrote past them stays; the second cut kept the 700 bytes in by then,
        // which the stop checkpointed, and the next attempt asks for the rest after them
        requests.map { it.range to it.ifMatch } shouldBe List(2) { S3ByteRange.From(400) to ETAG_1 }
        cutFirst.started?.from shouldBe 400
        secondCut shouldBe listOf(TransferAction.WantSlot(stoppedFirst.tag(4)))
        secondStop shouldBe listOf(TransferAction.Checkpoint(stoppedFirst.tag(5), stoppedFirst.destination.sink, 700))
        (last.range to last.ifMatch) shouldBe (S3ByteRange.From(700) to ETAG_1)
        stoppedFirst.started?.from shouldBe 700
    }

    @Test
    fun `a gate change in any phase of a file download asks for nothing and changes nothing, as no watchdog runs`() {
        // Given: a download of a 1,000-byte object; one running with 400 bytes in; a rebuilt `moving` record of 1,000
        // bytes whose partial is still there; and a rebuilt record pinned at 400 of 1,000 bytes
        val driver = Driver()
        val cancelled = Driver().running(wholeObject(1_000), 400)
        val moving = rebuild(record(TransferStatus.MOVING, bytes = 1_000, pin = ETAG_1, total = 1_000))
        val restarted = rebuild(record(TransferStatus.IN_PROGRESS, bytes = 400, pin = ETAG_1, total = 1_000))
        val unavailable = AttemptOutcome.Failed(s3Failure(500, "InternalError"))
        val rest = partialObject(400, 999, 1_000)

        // When: before each event of their lives, each machine is told the run gate closed, opened, and that the
        // network's and the grant's epochs grew under an open gate (§5.8). The first starts, resolves its key, is
        // checked and saved, waits for its slot, runs to 400 bytes, is paused and reports, checkpoints, resumes, fails
        // with S3's 500 and backs off, runs for the rest, is made durable, saved as moving and renamed; the second is
        // cancelled, reports and has its partial deleted; the third is bound, inspects its partial, is checked, made
        // durable, saved as moving and renamed; the fourth is bound, checked and granted its slot
        listOf(
            TransferEvent.Start,
            TransferEvent.Resolved("public/video.mp4"),
            TransferEvent.DestinationChecked,
            TransferEvent.Saved(WriteReason.KEY_RESOLVED),
            TransferEvent.SlotGranted(driver.tag(1)),
            TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)),
            TransferEvent.SpaceChecked(Long.MAX_VALUE),
            TransferEvent.Progress(driver.tag(1), 400),
            pause,
            TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false),
            TransferEvent.Checkpointed(driver.tag(2), 400),
            resume,
            TransferEvent.SlotGranted(driver.tag(3)),
            TransferEvent.AttemptEnded(driver.tag(3), unavailable, true)
        ).forEach { driver.afterGateChanges(it) }
        driver.now = checkNotNull(driver.machine.deadline) { "It backs off from the 500." }
        driver.afterGateChanges(TransferEvent.Due)
        val resumed = driver.afterGateChanges(TransferEvent.SlotGranted(driver.tag(4)))
        val completed = listOf(
            TransferEvent.AttemptStarted(driver.tag(4), rest),
            TransferEvent.Progress(driver.tag(4), 600),
            TransferEvent.AttemptEnded(driver.tag(4), get(rest, 600), true),
            TransferEvent.Checkpointed(driver.tag(4), 1_000),
            TransferEvent.Saved(WriteReason.MOVING),
            TransferEvent.Moved(1_000)
        ).map { driver.afterGateChanges(it) }.last()
        cancelled.afterGateChanges(cancel)
        cancelled.afterGateChanges(TransferEvent.AttemptEnded(cancelled.tag(1), AttemptOutcome.Interrupted, false))
        val deleted = cancelled.afterGateChanges(TransferEvent.PartialDeleted(cancelled.partial))
        val repaired = listOf(
            TransferEvent.Bound(testContext()),
            TransferEvent.Inspected(identity(1_000)),
            TransferEvent.DestinationChecked,
            TransferEvent.Checkpointed(moving.tag(1), 1_000),
            TransferEvent.Saved(WriteReason.MOVING),
            TransferEvent.Moved(1_000)
        ).map { moving.afterGateChanges(it) }.last()
        restarted.afterGateChanges(TransferEvent.Bound(testContext()))
        restarted.afterGateChanges(TransferEvent.DestinationChecked)
        val fromCheckpoint = restarted.afterGateChanges(TransferEvent.SlotGranted(restarted.tag(1)))

        // Then: in every phase, the gate changes asked for nothing, and left what each showed and its deadline as they
        // were, the backoff's too, and each next event was answered as by a copy that heard none (checked at each
        // step), as only an upload's watchdog follows the gate (§5.19). So the first resumed with If-Match, backed off
        // and asked for the rest, then completed; the cancel ended cancelled; the repair moved and completed; the
        // rebuild asked for the rest after its checkpoint with If-Match
        listOf(resumed, fromCheckpoint).map { actions ->
            val get = actions.single().shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.Get>().request
            get.range to get.ifMatch
        } shouldBe List(2) { S3ByteRange.From(400) to ETAG_1 }
        completed.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        driver.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
        deleted.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
        repaired.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        moving.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `a 412 saves the restart with no bytes and no pin before its next attempt asks from the first byte`() {
        // Given: a download paused at 400 bytes, checkpointed, and resumed with If-Match
        val driver = Driver().running(wholeObject(1_000), 400)
        driver.step(pause)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        driver.step(TransferEvent.Checkpointed(driver.tag(2), 400))
        driver.step(resume)
        driver.grant(3)

        // When: S3 answers the resumed attempt with 412, as for a replaced object
        val restarted = driver.step(
            TransferEvent.AttemptEnded(driver.tag(3), AttemptOutcome.Failed(s3Failure(412, "PreconditionFailed")), true)
        )
        val next = driver.grant(4)

        // Then: the restart's record first, restarted, with no bytes and no pin, then the next attempt's want; that
        // attempt asks for the whole object with no If-Match, so its effect cuts the partial to 0 (§5.13)
        val write = restarted.persisted().single()
        write.reason shouldBe WriteReason.OBJECT_CHANGED
        write.record.restarted shouldBe true
        write.record.bytesTransferred shouldBe 0
        write.record.pinnedETag.shouldBeNull()
        restarted.last() shouldBe TransferAction.WantSlot(driver.tag(4))
        next.range.shouldBeNull()
        next.ifMatch.shouldBeNull()
        driver.started?.from shouldBe 0
    }

    @Test
    fun `a cancel while running is saved at once, stops the attempt, and deletes the partial after its report`() {
        // Given: a running download with 400 bytes in
        val driver = Driver().running(wholeObject(1_000), 400)

        // When: it is cancelled, its stopped attempt reports, and its partial is deleted
        val cancelled = driver.step(cancel)
        val stateWhileEnding = driver.progress.state
        val reported = driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        val deleted = driver.step(TransferEvent.PartialDeleted(driver.partial))

        // Then: the stop and the cancelled record at once, as Swift saves a cancel, so a process death before the
        // report never resumes it; nothing deleted while the attempt may still write (§5.13), then the delete, and the
        // finish, cancelled, with no second terminal record
        cancelled.first() shouldBe TransferAction.StopAttempt(driver.tag(1))
        cancelled.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.TERMINAL, TransferStatus.CANCELLED, 0L))
        cancelled.persisted().single().record.lastError?.description shouldBe "The download was cancelled."
        stateWhileEnding shouldBe IN_PROGRESS
        reported shouldBe listOf(TransferAction.DeletePartial(driver.partial))
        deleted.persisted().shouldBeEmpty()
        deleted.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
        driver.progress.state shouldBe CANCELLED
    }

    @Test
    fun `a pause while waiting for a slot or backing off is saved paused, then checkpoints the bytes kept`() {
        // Given: a download waiting for its first slot, and two with 400 bytes kept after a failure: one retrying at
        // once for a skewed clock and waiting for its slot, the other backing off from S3's 500
        val first = Driver()
        first.checked()
        val waiting = Driver().running(wholeObject(1_000), 400)
        val skewed = AttemptOutcome.Failed(s3Failure(403, "RequestTimeTooSkewed"))
        waiting.step(TransferEvent.AttemptEnded(waiting.tag(1), skewed, true))
        val backingOff = Driver().running(wholeObject(1_000), 400)
        val unavailable = AttemptOutcome.Failed(s3Failure(500, "InternalError"))
        backingOff.step(TransferEvent.AttemptEnded(backingOff.tag(1), unavailable, true))
        val deadline = backingOff.machine.deadline

        // When: each is paused, and the two checkpoints report
        val pausedFirst = first.step(pause)
        val pausedWaiting = waiting.step(pause)
        val pausedBackingOff = backingOff.step(pause)
        val checkpoints = listOf(waiting.tag(3), backingOff.tag(2)).zip(listOf(waiting, backingOff)) { tag, driver ->
            driver.step(TransferEvent.Checkpointed(tag, 400))
        }

        // Then: each is saved paused at once, its slot want given up if it had one; with bytes kept and a pin, a
        // checkpoint follows, and saves them (§5.11)
        pausedFirst shouldBe listOf(TransferAction.CancelAttempt(first.tag(1)), pausedFirst[1])
        listOf(pausedFirst, pausedWaiting, pausedBackingOff).forEach { actions ->
            actions.persisted().map { it.reason to it.record.status } shouldBe
                listOf(WriteReason.PAUSED to TransferStatus.PAUSED)
        }
        pausedWaiting.first() shouldBe TransferAction.CancelAttempt(waiting.tag(2))
        pausedWaiting.last() shouldBe TransferAction.Checkpoint(waiting.tag(3), waiting.destination.sink, 400)
        deadline.shouldNotBeNull()
        pausedBackingOff.last() shouldBe TransferAction.Checkpoint(backingOff.tag(2), backingOff.destination.sink, 400)
        checkpoints.forEach { actions ->
            actions.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
                listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.PAUSED, 400L))
        }
    }

    @Test
    fun `a pause, a resume and a pause again while a stopped attempt reports are each saved as they are shown`() {
        // Given: a download paused at 400 bytes, checkpointed, resumed, its next attempt running
        val driver = Driver().running(wholeObject(1_000), 400)
        driver.step(pause)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        driver.step(TransferEvent.Checkpointed(driver.tag(2), 400))
        driver.step(resume)
        driver.grant(3)

        // When: it is paused, resumed and paused again before that attempt reports; then it reports
        val writes = listOf(pause, resume, pause).map { command -> driver.step(command).persisted() }
        val reported = driver.step(TransferEvent.AttemptEnded(driver.tag(3), AttemptOutcome.Interrupted, false))

        // Then: each is saved at once, paused, waiting, then paused (Swift parity); the report leaves it paused at its
        // checkpoint, with nothing more to save
        writes.map { actions -> actions.map { it.reason to it.record.status } } shouldBe listOf(
            listOf(WriteReason.PAUSED to TransferStatus.PAUSED),
            listOf(WriteReason.RESUMED to TransferStatus.WAITING),
            listOf(WriteReason.PAUSED to TransferStatus.PAUSED)
        )
        reported.shouldBeEmpty()
        driver.progress.state shouldBe PAUSED
    }

    @Test
    fun `an end waits for a checkpoint in flight to delete the partial, and one before any attempt deletes none`() {
        // Given: a download checkpointing its 8 MiB, and another whose local file is being checked
        val mib = 1024L * 1024
        val checkpointing = Driver().running(wholeObject(20 * mib), 8 * mib)
        val early = Driver()
        early.step(TransferEvent.Start)
        early.step(TransferEvent.Resolved("public/video.mp4"))

        // When: the first is cancelled, its attempt reports, then its checkpoint; the second is cancelled
        checkpointing.step(cancel)
        val reported = checkpointing.step(
            TransferEvent.AttemptEnded(checkpointing.tag(1), AttemptOutcome.Interrupted, false)
        )
        val checkpointed = checkpointing.step(TransferEvent.Checkpointed(checkpointing.tag(2), 8 * mib))
        val earlyCancel = early.step(cancel)

        // Then: the partial goes only once neither the attempt nor the checkpoint can write it; with no attempt ever
        // started there is none to delete, and the cancelled record and the finish come at once
        reported.shouldBeEmpty()
        checkpointed shouldBe listOf(TransferAction.DeletePartial(checkpointing.partial))
        earlyCancel.filterIsInstance<TransferAction.DeletePartial>().shouldBeEmpty()
        earlyCancel.persisted().single().record.status shouldBe TransferStatus.CANCELLED
        early.progress.state shouldBe CANCELLED
    }

    @Test
    fun `a cancel during the move's fsync waits for the move, and ends cancelled only if nothing can be moved`() {
        // Given: four downloads whose bodies are in, their last checkpoints, the move's fsync, running
        val drivers = List(4) { Driver().running(wholeObject(100), 100) }
        drivers.forEach { it.step(TransferEvent.AttemptEnded(it.tag(1), get(wholeObject(100), 100), true)) }
        val (moves, cut, notDurable, unopenable) = drivers
        val ending = listOf(cut, notDurable, unopenable)

        // When: each is paused, which changes nothing (T7), then cancelled; then the first's fsync holds every byte and
        // its rename is made, the second's holds fewer, as when something cut the partial, the third's fails, and the
        // fourth's finds the partial no longer the app's to open (spike S13, 2b)
        val paused = drivers.map { it.step(pause) }
        val cancelled = drivers.map { it.step(cancel) }
        val durable = moves.step(TransferEvent.Checkpointed(moves.tag(1), 100))
        val saved = moves.step(TransferEvent.Saved(WriteReason.MOVING))
        val moved = moves.step(TransferEvent.Moved(100))
        val short = cut.step(TransferEvent.Checkpointed(cut.tag(1), 70))
        val failed = notDurable.step(
            TransferEvent.CheckpointFailed(notDurable.tag(1), CoordinatorErrors.sinkFailed(IOException("EIO")))
        )
        val refused = unopenable.step(TransferEvent.Checkpointed(unopenable.tag(1), 0, unopenable = true))
        val deleted = ending.map { it.step(TransferEvent.PartialDeleted(it.partial)) }

        // Then: from the body's end the move decides (§5.13, §5.15): neither command asks for anything; the first is
        // saved as moving, renamed and completed; the others, with nothing to move, save the cancelled record, delete
        // the partial and end cancelled
        (paused + cancelled).forEach { it.shouldBeEmpty() }
        durable.persisted().single().reason shouldBe WriteReason.MOVING
        saved shouldBe listOf(TransferAction.Move(moves.partial, local))
        moved.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        moves.progress.state shouldBe COMPLETED
        listOf(short to cut, failed to notDurable, refused to unopenable).forEach { (actions, driver) ->
            actions.persisted().map { it.reason to it.record.status } shouldBe
                listOf(WriteReason.TERMINAL to TransferStatus.CANCELLED)
            actions.last() shouldBe TransferAction.DeletePartial(driver.partial)
        }
        deleted.forEach { actions ->
            actions.persisted().shouldBeEmpty()
            actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
                .shouldBeInstanceOf<AmplifyS3CancelledException>()
        }
        ending.forEach { it.progress.state shouldBe CANCELLED }
    }

    @Test
    fun `a pause while moving does nothing, and a cancel then waits for the rename, which decides`() {
        // Given: three downloads whose bytes are durable and saved as moving, renaming their partials
        val drivers = List(3) { Driver().running(wholeObject(100), 100) }
        drivers.forEach { driver ->
            driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(100), 100), true))
            driver.step(TransferEvent.Checkpointed(driver.tag(1), 100))
            driver.step(TransferEvent.Saved(WriteReason.MOVING))
        }
        val (succeeds, failsCancelled, fails) = drivers

        // When: the first is paused and cancelled, then its rename succeeds; the second is cancelled, then its rename
        // fails; the third's rename fails with no cancel
        val paused = succeeds.step(pause)
        val cancelledWhileMoving = succeeds.step(cancel)
        val moved = succeeds.step(TransferEvent.Moved(100))
        failsCancelled.step(cancel)
        val moveError = DownloadFileErrors.directory()
        val failedCancelled = failsCancelled.step(TransferEvent.MoveFailed(moveError))
        val failedAlone = fails.step(TransferEvent.MoveFailed(moveError))
        val deleted = listOf(failsCancelled, fails).map { it.step(TransferEvent.PartialDeleted(it.partial)) }

        // Then: neither the pause nor the cancel asks for anything (T7); a rename that succeeds completes the download,
        // and one that fails deletes the partial and ends it cancelled if a cancel came, its record saved first as a
        // cancel's is, else with the move's error, its record saved after the delete
        paused.shouldBeEmpty()
        cancelledWhileMoving.shouldBeEmpty()
        moved.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        succeeds.progress.state shouldBe COMPLETED
        failedCancelled.persisted().single().record.status shouldBe TransferStatus.CANCELLED
        failedCancelled.last() shouldBe TransferAction.DeletePartial(failsCancelled.partial)
        failedAlone shouldBe listOf(TransferAction.DeletePartial(fails.partial))
        deleted[0].persisted().shouldBeEmpty()
        deleted[0].finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
        deleted[1].persisted().single().record.status shouldBe TransferStatus.FAILED
        deleted[1].finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error shouldBe moveError
        failsCancelled.progress.state shouldBe CANCELLED
        fails.progress.state shouldBe FAILED
    }

    @Test
    fun `the first response asks once for the free space its rest needs, and too little stops and fails it`() {
        // Given: two downloads of a 1,000-byte object whose first responses came
        val drivers = List(2) { Driver() }
        val asks = drivers.map { driver ->
            driver.checked()
            driver.grant(1)
            driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        }
        val (short, roomy) = drivers

        // When: the first volume has 999 bytes free, one too few for its 1,000 bytes; the second has exactly enough, as
        // Swift's staging check takes it; and the second's attempt after a pause asks nothing again
        val failing = short.step(TransferEvent.SpaceChecked(999))
        val fine = roomy.step(TransferEvent.SpaceChecked(1_000))
        val reported = short.step(TransferEvent.AttemptEnded(short.tag(1), AttemptOutcome.Interrupted, false))
        val deleted = short.step(TransferEvent.PartialDeleted(short.partial))

        // Then: each asked about its local file's directory, once; too little stops the attempt, deletes the
        // partial and fails as the local file's, naming only byte counts; enough asks for nothing
        asks.forEach { it shouldBe listOf(TransferAction.CheckFreeSpace(local.parentFile!!)) }
        failing shouldBe listOf(TransferAction.StopAttempt(short.tag(1)))
        reported shouldBe listOf(TransferAction.DeletePartial(short.partial))
        val error = deleted.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3LocalFileException>()
        error.message shouldBe "The device has room for 999 more bytes, too few for the download's other 1000 bytes."
        error.recoverySuggestion shouldBe "Free up storage on the device, then start the download again."
        fine.shouldBeEmpty()
        roomy.step(pause)
        roomy.step(TransferEvent.AttemptEnded(roomy.tag(1), AttemptOutcome.Interrupted, false))
        roomy.step(resume)
        roomy.grant(2)
        roomy.step(TransferEvent.AttemptStarted(roomy.tag(2), wholeObject(1_000))).shouldBeEmpty()
    }

    @Test
    fun `a free-space answer that comes once every byte is in changes nothing, and an unknown one passes`() {
        // Given: a download whose body ended before its free-space answer, and another whose answer is unknown
        val late = Driver()
        late.checked()
        late.grant(1)
        late.step(TransferEvent.AttemptStarted(late.tag(1), wholeObject(100)))
        late.step(TransferEvent.AttemptEnded(late.tag(1), get(wholeObject(100), 100), true))
        val unknown = Driver()
        unknown.checked()
        unknown.grant(1)
        unknown.step(TransferEvent.AttemptStarted(unknown.tag(1), wholeObject(100)))

        // When: the first is told there is no space at all, the second that none could be read
        val afterTheBody = late.step(TransferEvent.SpaceChecked(0))
        val unread = unknown.step(TransferEvent.SpaceChecked(null))

        // Then: the bytes fit, as they are in: it goes on to the move; no answer is no reason to fail
        afterTheBody.shouldBeEmpty()
        late.step(TransferEvent.Checkpointed(late.tag(1), 100)).persisted().single().reason shouldBe WriteReason.MOVING
        unread.shouldBeEmpty()
        unknown.progress.state shouldBe IN_PROGRESS
    }

    @Test
    fun `the free space is held against the bytes still to come when it is read, and against none after the last`() {
        // Given: three downloads of a 1,000-byte object whose first responses came: two have 600 bytes of body in when
        // the answer comes, and the third every byte, then a pause, whose stopped attempt reported
        val drivers = List(3) { Driver() }
        drivers.forEach { driver ->
            driver.checked()
            driver.grant(1)
            driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        }
        val (fits, short, paused) = drivers
        listOf(fits, short).forEach { it.step(TransferEvent.Progress(it.tag(1), 600)) }
        paused.step(TransferEvent.Progress(paused.tag(1), 1_000))
        paused.step(pause)
        paused.step(TransferEvent.AttemptEnded(paused.tag(1), AttemptOutcome.Interrupted, false))

        // When: the first volume has room for exactly the other 400 bytes, the second for one byte fewer, and the
        // third's for none
        val enough = fits.step(TransferEvent.SpaceChecked(400))
        val tooFew = short.step(TransferEvent.SpaceChecked(399))
        val afterEveryByte = paused.step(TransferEvent.SpaceChecked(0))
        val pauseCheckpoint = paused.step(TransferEvent.Checkpointed(paused.tag(2), 1_000))
        short.step(TransferEvent.AttemptEnded(short.tag(1), AttemptOutcome.Interrupted, false))
        val failed = short.step(TransferEvent.PartialDeleted(short.partial))

        // Then: the bytes written since the ask need no more room, so the first goes on, and the second stops and fails
        // naming the 400 to come; every byte in shows the download fit, so the third stays paused, its pause's
        // checkpoint saved, its partial kept
        enough.shouldBeEmpty()
        tooFew shouldBe listOf(TransferAction.StopAttempt(short.tag(1)))
        failed.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe "The device has room for 399 more " +
            "bytes, too few for the download's other 400 bytes."
        afterEveryByte.shouldBeEmpty()
        pauseCheckpoint.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.CHECKPOINT, TransferStatus.PAUSED, 1_000L))
        pauseCheckpoint.filterIsInstance<TransferAction.DeletePartial>().shouldBeEmpty()
        paused.progress.state shouldBe PAUSED
    }

    @Test
    fun `a rebuilt download's first response needs room only for the rest after its checkpoint`() {
        // Given: two downloads rebuilt from a record pinned at 4,000 of 10,000 bytes, whose first responses here are
        // the 206s for the other 6,000
        val drivers = List(2) {
            rebuild(record(TransferStatus.IN_PROGRESS, bytes = 4_000, pin = ETAG_1, total = 10_000))
        }
        val asks = drivers.map { driver ->
            driver.step(TransferEvent.Bound(testContext()))
            driver.step(TransferEvent.DestinationChecked)
            driver.grant(1)
            driver.step(TransferEvent.AttemptStarted(driver.tag(1), partialObject(4_000, 9_999, 10_000)))
        }
        val (fits, short) = drivers

        // When: one volume has room for exactly those 6,000 bytes, the other for one byte fewer
        val enough = fits.step(TransferEvent.SpaceChecked(6_000))
        val tooFew = short.step(TransferEvent.SpaceChecked(5_999))
        short.step(TransferEvent.AttemptEnded(short.tag(1), AttemptOutcome.Interrupted, false))
        val failed = short.step(TransferEvent.PartialDeleted(short.partial))

        // Then: each asked once; the bytes its checkpoint holds need no room again (§5.15), so the first goes on, and
        // the second stops, its error naming the 6,000 bytes to come
        asks.forEach { it shouldBe listOf(TransferAction.CheckFreeSpace(local.parentFile!!)) }
        enough.shouldBeEmpty()
        tooFew shouldBe listOf(TransferAction.StopAttempt(short.tag(1)))
        failed.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe "The device has room for 5999 more " +
            "bytes, too few for the download's other 6000 bytes."
    }

    @Test
    fun `a file download takes a response larger than an array holds, which only downloadData refuses`() {
        // Given: a download whose first response is S3's 200 for a 3 GiB object
        val size = 3L * 1024 * 1024 * 1024
        val driver = Driver()
        driver.checked()
        driver.grant(1)

        // When
        val taken = driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(size)))

        // Then: no array's limit (D48), only the free-space check; it runs on, out of 3 GiB
        taken shouldBe listOf(TransferAction.CheckFreeSpace(local.parentFile!!))
        driver.progress shouldBe S3TransferProgress(0, size, IN_PROGRESS)
    }

    @Test
    fun `a checkpoint whose fsync fails ends the download as the local file's, deleting the partial`() {
        // Given: a download whose body is in, its last checkpoint running; one checkpointing its first 8 MiB while its
        // attempt runs; and one cancelled while that checkpoint runs, its stopped attempt already reported
        val mib = 1024L * 1024
        val finishing = Driver().running(wholeObject(100), 100)
        finishing.step(TransferEvent.AttemptEnded(finishing.tag(1), get(wholeObject(100), 100), true))
        val running = Driver().running(wholeObject(20 * mib), 8 * mib)
        val ending = Driver().running(wholeObject(20 * mib), 8 * mib)
        ending.step(cancel)
        ending.step(TransferEvent.AttemptEnded(ending.tag(1), AttemptOutcome.Interrupted, false))

        // When: each fsync fails, as for EIO; the second's attempt then reports; each partial is deleted
        val error = CoordinatorErrors.sinkFailed(IOException("EIO"))
        val atTheEnd = finishing.step(TransferEvent.CheckpointFailed(finishing.tag(1), error))
        val midway = running.step(TransferEvent.CheckpointFailed(running.tag(2), error))
        val stopped = running.step(TransferEvent.AttemptEnded(running.tag(1), AttemptOutcome.Interrupted, false))
        val whileEnding = ending.step(TransferEvent.CheckpointFailed(ending.tag(2), error))
        val deleted = listOf(finishing, running, ending).map { it.step(TransferEvent.PartialDeleted(it.partial)) }

        // Then: a partial that can't be made durable can't be moved or resumed from: the running attempt is stopped
        // first, then the partial deleted, and the failed record saved before the finish; the cancel's end goes on
        atTheEnd shouldBe listOf(TransferAction.DeletePartial(finishing.partial))
        midway shouldBe listOf(TransferAction.StopAttempt(running.tag(1)))
        stopped shouldBe listOf(TransferAction.DeletePartial(running.partial))
        whileEnding shouldBe listOf(TransferAction.DeletePartial(ending.partial))
        deleted.take(2).forEach { actions ->
            actions.persisted().single().record.status shouldBe TransferStatus.FAILED
            actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error shouldBe error
        }
        deleted[2].persisted().shouldBeEmpty()
        deleted[2].finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
    }

    @Test
    fun `a partial found shorter than the bytes kept goes on from what it holds, uncounted, still pinned`() {
        // Given: a download paused at 600 bytes and resumed, whose partial something cut to 250 bytes meanwhile
        val driver = Driver().running(wholeObject(1_000), 600)
        driver.step(pause)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        driver.step(TransferEvent.Checkpointed(driver.tag(2), 600))
        driver.step(resume)
        driver.grant(3)

        // When: the resumed attempt finds the partial holding 250 bytes, before sending anything
        val found = driver.step(
            TransferEvent.AttemptEnded(driver.tag(3), AttemptOutcome.Failed(PartialFileShortened(250)), true)
        )
        val next = driver.grant(4)

        // Then: the next attempt wants its slot at once, with no backoff, and asks for the rest after 250 bytes with
        // If-Match; progress doesn't fall (T9)
        found shouldBe listOf(TransferAction.WantSlot(driver.tag(4)))
        next.range shouldBe S3ByteRange.From(250)
        next.ifMatch shouldBe ETAG_1
        driver.started?.from shouldBe 250
        driver.progress.transferredBytes shouldBe 600
    }

    @Test
    fun `a partial the app may no longer open goes on from 0 under its next name, saved before an attempt makes it`() {
        // Given: a rebuilt download pinned at 400 of 1,000 bytes, bound and its local file checked, whose first attempt
        // finds its partial there but no longer the app's to open, as after a device crash (spike S13, 2b)
        val driver = rebuild(record(TransferStatus.IN_PROGRESS, bytes = 400, pin = ETAG_1, total = 1_000))
        driver.step(TransferEvent.Bound(testContext()))
        driver.step(TransferEvent.DestinationChecked)
        driver.grant(1)
        val first = checkNotNull(driver.started).sink.shouldBeInstanceOf<PartialFileSink>().file

        // When: it reports so; the record that names the next partial is saved; the next attempt gets the object, and
        // its partial is made durable, saved as moving and renamed
        val found = driver.step(
            TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Failed(PartialFileUnopenable()), true)
        )
        val whileSaving = driver.progress
        val saved = driver.step(TransferEvent.Saved(WriteReason.RESTARTED))
        val next = driver.grant(2)
        val sink = checkNotNull(driver.started).sink.shouldBeInstanceOf<PartialFileSink>()
        driver.step(TransferEvent.AttemptStarted(driver.tag(2), wholeObject(1_000)))
        driver.step(TransferEvent.SpaceChecked(Long.MAX_VALUE))
        val ended = driver.step(TransferEvent.AttemptEnded(driver.tag(2), get(wholeObject(1_000), 1_000), true))
        val durable = driver.step(TransferEvent.Checkpointed(driver.tag(2), 1_000))
        val moving = driver.step(TransferEvent.Saved(WriteReason.MOVING))
        val moved = driver.step(TransferEvent.Moved(1_000))

        // Then: the old partial's delete, and a confirmed record naming the next partial, with no bytes and still
        // pinned; no attempt until that record is saved, showing waiting and the bytes received (T9); then the whole
        // object from byte 0 with If-Match into the next partial, which the move renames onto the local file
        val nextPartial = File(local.parentFile, DownloadDestination.partialName(local, TransferId("rebuilt"), 1))
        first shouldBe rebuiltPartial
        found.size shouldBe 2
        found.first() shouldBe TransferAction.DeletePartial(rebuiltPartial)
        val write = found.persisted().single()
        write.reason shouldBe WriteReason.RESTARTED
        write.confirm shouldBe true
        write.record.partialName shouldBe nextPartial.name
        write.record.bytesTransferred shouldBe 0
        write.record.pinnedETag shouldBe ETAG_1
        write.record.status shouldBe TransferStatus.WAITING
        whileSaving shouldBe S3TransferProgress(400, 1_000, WAITING)
        saved shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        next.range.shouldBeNull()
        next.ifMatch shouldBe ETAG_1
        driver.started?.from shouldBe 0
        sink.file shouldBe nextPartial
        ended shouldBe listOf(TransferAction.Checkpoint(driver.tag(2), sink, 1_000))
        durable.persisted().single().record.partialName shouldBe nextPartial.name
        moving shouldBe listOf(TransferAction.Move(nextPartial, local))
        moved.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        driver.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `a next partial name refused too ends the download as the local file's, once the old delete reports`() {
        // Given: a rebuilt download that went on under its next partial name, its record saved, its old partial's
        // delete not yet reported
        val driver = rebuild(record(TransferStatus.IN_PROGRESS, bytes = 400, pin = ETAG_1, total = 1_000))
        driver.step(TransferEvent.Bound(testContext()))
        driver.step(TransferEvent.DestinationChecked)
        driver.grant(1)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Failed(PartialFileUnopenable()), true))
        driver.step(TransferEvent.Saved(WriteReason.RESTARTED))
        driver.grant(2)
        val nextPartial = File(local.parentFile, DownloadDestination.partialName(local, TransferId("rebuilt"), 1))

        // When: its next attempt finds that the folder refuses the next name too; then the old partial's delete
        // reports, failed or not, then the next partial's
        val refused = DownloadFileErrors.refusedName()
        val ended = driver.step(TransferEvent.AttemptEnded(driver.tag(2), AttemptOutcome.Failed(refused), true))
        val oldDeleted = driver.step(TransferEvent.PartialDeleted(rebuiltPartial))
        val nextDeleted = driver.step(TransferEvent.PartialDeleted(nextPartial))

        // Then: no retry: the end waits for the old partial's delete, then deletes the next partial, then saves the
        // failure before the finish, the local file's error
        ended.shouldBeEmpty()
        oldDeleted shouldBe listOf(TransferAction.DeletePartial(nextPartial))
        nextDeleted.persisted().single().record.status shouldBe TransferStatus.FAILED
        nextDeleted.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error shouldBe refused
    }

    @Test
    fun `the old partial's delete holds back no attempt, and its report, its delete failed or not, changes nothing`() {
        // Given: a rebuilt download whose partial the app may no longer open, gone on under its next partial name
        val driver = rebuild(record(TransferStatus.IN_PROGRESS, bytes = 400, pin = ETAG_1, total = 1_000))
        driver.step(TransferEvent.Bound(testContext()))
        driver.step(TransferEvent.DestinationChecked)
        driver.grant(1)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Failed(PartialFileUnopenable()), true))

        // When: the record is saved before the old partial's delete reports; the next attempt runs to 300 bytes; then
        // that delete reports, as the coordinator reports a delete that failed too
        val saved = driver.step(TransferEvent.Saved(WriteReason.RESTARTED))
        driver.grant(2)
        driver.step(TransferEvent.AttemptStarted(driver.tag(2), wholeObject(1_000)))
        driver.step(TransferEvent.SpaceChecked(Long.MAX_VALUE))
        driver.step(TransferEvent.Progress(driver.tag(2), 300))
        val reported = driver.step(TransferEvent.PartialDeleted(rebuiltPartial))
        val shown = driver.progress
        val cancelled = driver.step(cancel)

        // Then: the next attempt was wanted without waiting for the delete, whose report changes nothing; the
        // download runs on until its cancel, which stops its attempt as any cancel does
        saved shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        reported.shouldBeEmpty()
        shown shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
        cancelled.first() shouldBe TransferAction.StopAttempt(driver.tag(2))
    }

    @Test
    fun `a checkpoint of the old partial still in flight when it is found unopenable no longer counts`() {
        // Given: a download paused at 600 bytes, whose pause's checkpoint is still running when it is resumed, and
        // whose resumed attempt finds that the app may no longer open its partial
        val driver = Driver().running(wholeObject(1_000), 600)
        driver.step(pause)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        driver.step(resume)
        driver.grant(3)
        driver.step(TransferEvent.AttemptEnded(driver.tag(3), AttemptOutcome.Failed(PartialFileUnopenable()), true))

        // When: that checkpoint reports its 600 bytes, then the record naming the next partial is saved
        val checkpointed = driver.step(TransferEvent.Checkpointed(driver.tag(2), 600))
        val saved = driver.step(TransferEvent.Saved(WriteReason.RESTARTED))
        driver.grant(4)

        // Then: no record claims the old partial's bytes for the next one, and the next attempt asks from byte 0
        checkpointed.shouldBeEmpty()
        saved shouldBe listOf(TransferAction.WantSlot(driver.tag(4)))
        driver.started?.from shouldBe 0
    }

    @Test
    fun `a paused attempt that finds its partial unopenable is saved under the next name, and paused once saved`() {
        // Given: a rebuilt download of a record naming its partial's second generation, its first attempt paused before
        // it reports that the app may no longer open that partial
        val second = DownloadDestination.partialName(local, TransferId("rebuilt"), 2)
        val driver = rebuild(
            record(TransferStatus.IN_PROGRESS, bytes = 400, pin = ETAG_1, total = 1_000).copy(partialName = second)
        )
        driver.step(TransferEvent.Bound(testContext()))
        driver.step(TransferEvent.DestinationChecked)
        driver.grant(1)
        driver.step(pause)

        // When: the stopped attempt reports so; the record is saved; the download is resumed
        val reported = driver.step(
            TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Failed(PartialFileUnopenable()), false)
        )
        val saved = driver.step(TransferEvent.Saved(WriteReason.RESTARTED))
        val stateWhenSaved = driver.progress.state
        driver.step(resume)
        val next = driver.grant(2)

        // Then: the second generation's partial is deleted and the third's named, paused, with no bytes; once saved it
        // stays paused, and its resume asks for the whole object with If-Match into the third generation's partial
        val third = DownloadDestination.partialName(local, TransferId("rebuilt"), 3)
        reported.first() shouldBe TransferAction.DeletePartial(File(local.parentFile, second))
        val write = reported.persisted().single()
        write.record.partialName shouldBe third
        write.record.status shouldBe TransferStatus.PAUSED
        write.record.bytesTransferred shouldBe 0
        saved.shouldBeEmpty()
        stateWhenSaved shouldBe PAUSED
        next.range.shouldBeNull()
        next.ifMatch shouldBe ETAG_1
        checkNotNull(driver.started).sink.shouldBeInstanceOf<PartialFileSink>().file.name shouldBe third
    }

    @Test
    fun `a final checkpoint that holds fewer bytes than the data resumes instead of moving`() {
        // Given: a download whose body is in, all 1,000 bytes
        val driver = Driver().running(wholeObject(1_000), 1_000)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(1_000), 1_000), true))

        // When: its fsync finds the partial holding 700 of them, as when something cut it since
        val durable = driver.step(TransferEvent.Checkpointed(driver.tag(1), 700))
        val next = driver.grant(2)

        // Then: no moving record and no move: the rest is asked for after 700 bytes, pinned
        durable shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        next.range shouldBe S3ByteRange.From(700)
        next.ifMatch shouldBe ETAG_1
    }

    @Test
    fun `a final fsync that finds the partial unopenable goes on under the next name, an empty object's partial too`() {
        // Given: rebuilt downloads pinned with every byte checkpointed, 1,000 of 1,000 and an empty object's 0 of 0, as
        // a pause after its 200 leaves it, each bound and its local file checked, so the move's fsync is the first to
        // open its partial
        val drivers = listOf(1_000L, 0L).map { size ->
            rebuild(record(TransferStatus.IN_PROGRESS, bytes = size, pin = ETAG_1, total = size)).apply {
                step(TransferEvent.Bound(testContext()))
                step(TransferEvent.DestinationChecked)
            }
        }
        val (whole, empty) = drivers

        // When: each fsync finds its partial there but no longer the app's to open (spike S13, 2b), and the record
        // naming the next partial is saved; the first's next attempt is granted; the empty object's next partial is
        // made durable, saved as moving and renamed
        val found = drivers.map { it.step(TransferEvent.Checkpointed(it.tag(1), 0, unopenable = true)) }
        val saved = drivers.map { it.step(TransferEvent.Saved(WriteReason.RESTARTED)) }
        val next = whole.grant(2)
        val durable = empty.step(TransferEvent.Checkpointed(empty.tag(2), 0))
        val moving = empty.step(TransferEvent.Saved(WriteReason.MOVING))
        val moved = empty.step(TransferEvent.Moved(0))

        // Then: neither is saved as moving, the empty one's 0 bytes not taken for every byte: each deletes the old
        // partial and names the next, confirmed, waiting, with no bytes and still pinned; then the first asks for the
        // whole object from byte 0 with If-Match, and the empty object's next partial, made by its fsync, is moved onto
        // the local file with no request
        val nextPartial = File(local.parentFile, DownloadDestination.partialName(local, TransferId("rebuilt"), 1))
        found.forEach { actions ->
            actions.first() shouldBe TransferAction.DeletePartial(rebuiltPartial)
            val write = actions.persisted().single()
            write.reason shouldBe WriteReason.RESTARTED
            write.confirm shouldBe true
            write.record.status shouldBe TransferStatus.WAITING
            write.record.partialName shouldBe nextPartial.name
            write.record.bytesTransferred shouldBe 0
            write.record.pinnedETag shouldBe ETAG_1
        }
        saved[0] shouldBe listOf(TransferAction.WantSlot(whole.tag(2)))
        next.range.shouldBeNull()
        next.ifMatch shouldBe ETAG_1
        whole.started?.from shouldBe 0
        val checkpoint = saved[1].single().shouldBeInstanceOf<TransferAction.Checkpoint>()
        checkpoint.bytes shouldBe 0
        checkpoint.sink.shouldBeInstanceOf<PartialFileSink>().file shouldBe nextPartial
        durable.persisted().single().reason shouldBe WriteReason.MOVING
        moving shouldBe listOf(TransferAction.Move(nextPartial, local))
        moved.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        empty.progress shouldBe S3TransferProgress(0, 0, COMPLETED)
    }

    @Test
    fun `a checkpoint that finds the partial unopenable before the move saves nothing, and an end waiting goes on`() {
        // Given: a download paused at 600 bytes, its pause's checkpoint running; and one cancelled while its 8 MiB
        // checkpoint runs, its stopped attempt already reported
        val mib = 1024L * 1024
        val paused = Driver().running(wholeObject(1_000), 600)
        paused.step(pause)
        paused.step(TransferEvent.AttemptEnded(paused.tag(1), AttemptOutcome.Interrupted, false))
        val ending = Driver().running(wholeObject(20 * mib), 8 * mib)
        ending.step(cancel)
        ending.step(TransferEvent.AttemptEnded(ending.tag(1), AttemptOutcome.Interrupted, false))

        // When: each checkpoint finds its partial no longer the app's to open; the first is resumed
        val whilePaused = paused.step(TransferEvent.Checkpointed(paused.tag(2), 0, unopenable = true))
        paused.step(resume)
        val next = paused.grant(3)
        val whileEnding = ending.step(TransferEvent.Checkpointed(ending.tag(2), 0, unopenable = true))

        // Then: as a checkpoint that made nothing more durable, the paused one saves nothing and keeps its partial's
        // name and its 600 bytes, which its next attempt asks after, as it finds the partial unopenable before it
        // sends anything; the end, which waited for that checkpoint, deletes the partial
        whilePaused.shouldBeEmpty()
        next.range shouldBe S3ByteRange.From(600)
        next.ifMatch shouldBe ETAG_1
        checkNotNull(paused.started).sink.shouldBeInstanceOf<PartialFileSink>().file shouldBe paused.partial
        whileEnding shouldBe listOf(TransferAction.DeletePartial(ending.partial))
    }

    @Test
    fun `an empty object is made durable at 0 bytes, then moved`() {
        // Given: a download of an object with no byte
        val driver = Driver()
        driver.checked()
        driver.grant(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(0)))

        // When: its attempt ends with no body, and its empty partial is made durable and saved as moving
        val ended = driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(0), 0), true))
        driver.step(TransferEvent.Checkpointed(driver.tag(1), 0))
        val saved = driver.step(TransferEvent.Saved(WriteReason.MOVING))
        val moved = driver.step(TransferEvent.Moved(0))

        // Then: the empty file's checkpoint, which makes it, then its rename and an empty result (V2-D35)
        ended shouldBe listOf(TransferAction.Checkpoint(driver.tag(1), driver.destination.sink, 0))
        saved shouldBe listOf(TransferAction.Move(driver.partial, local))
        moved.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        driver.progress shouldBe S3TransferProgress(0, 0, COMPLETED)
    }

    @Test
    fun `a rebuilt download restarts from its checkpoint with If-Match once bound, its progress from the checkpoint`() {
        // Given: an in-progress record pinned at 4,000 of 10,000 bytes, and one with no pin
        val pinned = record(TransferStatus.IN_PROGRESS, bytes = 4_000, pin = ETAG_1, total = 10_000)
        val unpinned = record(TransferStatus.IN_PROGRESS, bytes = 4_000, pin = null, total = 10_000)
        val drivers = listOf(pinned, unpinned).map { rebuild(it) }
        val before = drivers.map { it.progress }

        // When: each is bound, its local file checked, and its first attempt granted
        val bound = drivers.map { it.step(TransferEvent.Bound(testContext())) }
        drivers.forEach { it.step(TransferEvent.DestinationChecked) }
        val requests = drivers.map { it.grant(1) }

        // Then: each waits for a context, showing its checkpoint; once bound it saves its restart, dated from now, and
        // checks its local file; the pinned one asks for the rest after its checkpoint with If-Match, the other for
        // the whole object again (§5.15)
        before shouldBe List(2) { S3TransferProgress(4_000, 10_000, WAITING) }
        bound.forEach { actions ->
            actions.persisted().map { it.reason } shouldBe listOf(WriteReason.RESTARTED)
            actions.last() shouldBe TransferAction.CheckDestination(local)
        }
        requests[0].range shouldBe S3ByteRange.From(4_000)
        requests[0].ifMatch shouldBe ETAG_1
        requests[1].range.shouldBeNull()
        requests[1].ifMatch.shouldBeNull()
        drivers[0].started?.from shouldBe 4_000
        drivers[1].started?.from shouldBe 0
    }

    @Test
    fun `a rebuilt paused download stays paused when bound, and goes on from its checkpoint at its resume`() {
        // Given: a paused record pinned at 4,000 bytes
        val driver = rebuild(record(TransferStatus.PAUSED, bytes = 4_000, pin = ETAG_1, total = 10_000))

        // When: it is bound, then resumed, its local file checked
        val bound = driver.step(TransferEvent.Bound(testContext()))
        val stateWhenBound = driver.progress.state
        val resumed = driver.step(resume)
        driver.step(TransferEvent.DestinationChecked)
        val request = driver.grant(1)

        // Then: nothing at the bind, still paused; the resume saves it waiting and checks the local file first
        bound.shouldBeEmpty()
        stateWhenBound shouldBe PAUSED
        resumed.persisted().single().reason shouldBe WriteReason.RESUMED
        resumed.last() shouldBe TransferAction.CheckDestination(local)
        request.range shouldBe S3ByteRange.From(4_000)
        request.ifMatch shouldBe ETAG_1
    }

    @Test
    fun `a rebuilt moving download completes if its rename was made, moves if it wasn't, and starts again otherwise`() {
        // Given: four moving records of 1,000 bytes
        val drivers = List(4) { rebuild(record(TransferStatus.MOVING, bytes = 1_000, pin = ETAG_1, total = 1_000)) }
        val (renamed, notRenamed, lost, replaced) = drivers

        // When: each is bound and inspects its partial: the first's is gone and its local file has 1,000 bytes; the
        // second's is still there; the third's is gone, and so is its local file; the fourth's is gone, and its local
        // file has 700 bytes, another file than the one its rename would have made
        val inspections = drivers.map { it.step(TransferEvent.Bound(testContext())) }
        renamed.step(TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()))
        val completed = renamed.step(TransferEvent.Inspected(identity(1_000)))
        val stillThere = notRenamed.step(TransferEvent.Inspected(identity(1_000)))
        notRenamed.step(TransferEvent.DestinationChecked).single().shouldBeInstanceOf<TransferAction.Checkpoint>()
        val removed = notRenamed.step(TransferEvent.Checkpointed(notRenamed.tag(1), 1_000))
        lost.step(TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()))
        val restarted = lost.step(TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()))
        replaced.step(TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()))
        val otherFile = replaced.step(TransferEvent.Inspected(identity(700)))

        // Then: each first inspects its partial, then, if gone, its local file (§5.22). The renamed one completes with
        // no request, its item from the record; the other is checked, made durable and saved as moving again; the
        // lost one, and the one whose local file has other bytes, save a restart with no bytes and check their local
        // files before asking from 0
        inspections.forEach { it shouldBe listOf(TransferAction.Inspect(renamed.partial)) }
        completed.persisted().single().record.status shouldBe TransferStatus.COMPLETED
        completed.finish().outcome.shouldBeInstanceOf<Result.Success<*>>().data
            .shouldBeInstanceOf<TransferValue.Download>()
            .result.item.eTag shouldBe ETAG_1
        renamed.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
        stillThere shouldBe listOf(TransferAction.CheckDestination(local))
        removed.persisted().map { it.reason to it.record.status } shouldBe
            listOf(WriteReason.MOVING to TransferStatus.MOVING)
        listOf(restarted, otherFile).forEach { actions ->
            actions.filterIsInstance<TransferAction.Finish>().shouldBeEmpty()
            actions.persisted().map { it.reason to it.record.bytesTransferred } shouldBe
                listOf(WriteReason.RESTARTED to 0L)
            actions.last() shouldBe TransferAction.CheckDestination(local)
        }
    }

    @Test
    fun `a rebuilt moving download with no pin completes if its rename was made, and moves its partial if not`() {
        // Given: two moving records of 1,000 bytes whose response had no ETag, as an endpoint other than S3 may send
        val drivers = List(2) { rebuild(record(TransferStatus.MOVING, bytes = 1_000, pin = null, total = 1_000)) }
        val (renamed, notRenamed) = drivers

        // When: each is bound; the first's partial is gone and its local file has 1,000 bytes; the second's partial is
        // still there, and it is checked and made durable
        drivers.forEach { it.step(TransferEvent.Bound(testContext())) }
        renamed.step(TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()))
        val completed = renamed.step(TransferEvent.Inspected(identity(1_000)))
        notRenamed.step(TransferEvent.Inspected(identity(1_000)))
        val checked = notRenamed.step(TransferEvent.DestinationChecked)
        val durable = notRenamed.step(TransferEvent.Checkpointed(notRenamed.tag(1), 1_000))

        // Then: every byte was durable at the moving write, so neither needs a pin or a request (§5.22): the first
        // completes; the second is made durable, saved as moving with its 1,000 bytes, and renamed
        completed.persisted().single().record.status shouldBe TransferStatus.COMPLETED
        completed.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
        checked.single().shouldBeInstanceOf<TransferAction.Checkpoint>().bytes shouldBe 1_000
        durable.persisted().map { Triple(it.reason, it.record.status, it.record.bytesTransferred) } shouldBe
            listOf(Triple(WriteReason.MOVING, TransferStatus.MOVING, 1_000L))
    }

    @Test
    fun `a cancel, a failure or a pause during a moving download's repair leaves the rename it made complete`() {
        // Given: moving records of 1,000 bytes whose rename was made, rebuilt
        // When: each is cancelled, failed by startup cleanup or paused, before its bind, while its partial is inspected
        // or while its local file is; then its partial is found gone, and its local file at the record's bytes
        val repairs = repairs(
            TransferEvent.Bound(testContext()),
            TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()),
            TransferEvent.Inspected(identity(1_000))
        )

        // Then: the repair is part of the move, which decides (§5.13, §5.15): no input asks for anything, or shows the
        // download paused or ended, and each completes, saving only its result and deleting nothing
        repairs.forEach { repair ->
            withClue(repair.name) {
                repair.answered.shouldBeEmpty()
                repair.shown shouldBe IN_PROGRESS
                repair.actions.persisted().map { it.record.status } shouldBe listOf(TransferStatus.COMPLETED)
                repair.actions.filterIsInstance<TransferAction.DeletePartial>().shouldBeEmpty()
                repair.actions.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
            }
        }
    }

    @Test
    fun `a cancel, a failure or a pause during a moving download's repair has a partial still there moved`() {
        // Given: moving records of 1,000 bytes whose rename wasn't made, rebuilt
        // When: each is cancelled, failed or paused, before its bind, while its partial is inspected, or while its
        // local file is checked; then its partial is found, checked, made durable, saved as moving and renamed. Two
        // more are cancelled while their partials are inspected, then can't be moved: one's rename fails, one's check
        val steps = listOf(
            TransferEvent.Bound(testContext()),
            TransferEvent.Inspected(identity(1_000)),
            TransferEvent.DestinationChecked,
            TransferEvent.Checkpointed(AttemptTag(TransferId("rebuilt"), 0, 1), 1_000),
            TransferEvent.Saved(WriteReason.MOVING),
            TransferEvent.Moved(1_000)
        )
        val repairs = repairs(*steps.toTypedArray())
        val deleted = TransferEvent.PartialDeleted(rebuiltPartial)
        val renameFails = Repair(
            "a rename that fails",
            cancel,
            at = 1,
            steps.dropLast(1) + TransferEvent.MoveFailed(DownloadFileErrors.moveFailed(IOException("EIO"))) + deleted
        )
        val checkFails = Repair(
            "a check that fails",
            cancel,
            at = 1,
            steps.take(2) + TransferEvent.DestinationFailed(DownloadFileErrors.directory()) + deleted
        )

        // Then: no input asks for anything, and each partial is moved: the moving record, the rename, then the result.
        // A move that can't be made ends the download cancelled, its record saved first, its partial deleted
        repairs.forEach { repair ->
            withClue(repair.name) {
                repair.answered.shouldBeEmpty()
                repair.shown shouldBe IN_PROGRESS
                repair.actions.persisted().map { it.record.status } shouldBe
                    listOf(TransferStatus.MOVING, TransferStatus.COMPLETED)
                repair.actions.filterIsInstance<TransferAction.Move>() shouldBe
                    listOf(TransferAction.Move(rebuiltPartial, local))
                repair.actions.finish().outcome.shouldBeInstanceOf<Result.Success<*>>()
            }
        }
        listOf(renameFails to listOf(TransferStatus.MOVING), checkFails to emptyList()).forEach { (repair, before) ->
            withClue(repair.name) {
                repair.answered.shouldBeEmpty()
                repair.actions.persisted().map { it.record.status } shouldBe before + TransferStatus.CANCELLED
                repair.actions.filterIsInstance<TransferAction.DeletePartial>() shouldBe
                    listOf(TransferAction.DeletePartial(rebuiltPartial))
                repair.actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
                    .shouldBeInstanceOf<AmplifyS3CancelledException>()
            }
        }
    }

    @Test
    fun `a moving download's repair with nothing to move ends as a cancel or failure meanwhile says, else restarts`() {
        // Given: moving records of 1,000 bytes whose partial and local file are both gone, rebuilt
        // When: each is cancelled, failed or paused, before its bind, while its partial is inspected, or while its
        // local file is; then both are found gone, and any partial deleted
        val repairs = repairs(
            TransferEvent.Bound(testContext()),
            TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()),
            TransferEvent.InspectFailed(DownloadFileErrors.missingDirectory()),
            TransferEvent.PartialDeleted(rebuiltPartial)
        )

        // Then: no input asks for anything; with nothing moved, a cancel ends the download cancelled, its record saved
        // before the delete, and startup cleanup's failure with its error, saved after; neither saves a restart. A
        // pause did nothing: the download starts again, saved as a restart with no bytes, checking its local file
        repairs.forEach { repair ->
            withClue(repair.name) {
                repair.answered.shouldBeEmpty()
                repair.shown shouldBe IN_PROGRESS
                val writes = repair.actions.persisted().map { it.reason to it.record.status }
                val delete = repair.actions.indexOf(TransferAction.DeletePartial(rebuiltPartial))
                val write = repair.actions.indexOfFirst { it is TransferAction.Persist }
                when (repair.input) {
                    cancel -> {
                        writes shouldBe listOf(WriteReason.TERMINAL to TransferStatus.CANCELLED)
                        write shouldBeLessThan delete
                        repair.actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error
                            .shouldBeInstanceOf<AmplifyS3CancelledException>()
                    }
                    pause -> {
                        writes shouldBe listOf(WriteReason.RESTARTED to TransferStatus.WAITING)
                        repair.actions.persisted().single().record.bytesTransferred shouldBe 0
                        repair.actions.last() shouldBe TransferAction.CheckDestination(local)
                        repair.driver.progress.state shouldBe WAITING
                    }
                    else -> {
                        writes shouldBe listOf(WriteReason.TERMINAL to TransferStatus.FAILED)
                        write shouldBeGreaterThan delete
                        repair.actions.finish().outcome.shouldBeInstanceOf<Result.Failure<*>>().error shouldBe stale
                    }
                }
            }
        }
    }

    @Test
    fun `a rebuilt record whose checkpoint holds every byte is made durable and moved, asking for nothing`() {
        // Given: an in-progress record pinned at 1,000 of 1,000 bytes, as a checkpoint at the body's end leaves it
        val driver = rebuild(record(TransferStatus.IN_PROGRESS, bytes = 1_000, pin = ETAG_1, total = 1_000))

        // When: it is bound and its local file checked, then made durable
        driver.step(TransferEvent.Bound(testContext()))
        val checked = driver.step(TransferEvent.DestinationChecked)
        val durable = driver.step(TransferEvent.Checkpointed(driver.tag(1), 1_000))

        // Then: no slot and no request, only the move: its fsync, then its moving write (§5.15)
        checked.single().shouldBeInstanceOf<TransferAction.Checkpoint>().bytes shouldBe 1_000
        durable.persisted().single().reason shouldBe WriteReason.MOVING
    }

    @Test
    fun `a ranged download's records keep its range, and its rebuild asks for the rest of it with If-Match`() {
        // Given: a download of bytes 100 to 1,099 of a 5,000-byte object paused at 400 bytes, and its record, rebuilt
        val range = S3ByteRange.Closed(100, 1_099)
        val driver = Driver(range).running(partialObject(100, 1_099, 5_000), 400)
        val writes = driver.step(pause).persisted().toMutableList()
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        writes += driver.step(TransferEvent.Checkpointed(driver.tag(2), 400)).persisted()
        val rebuilt = rebuild(writes.last().record.copy(revision = 3, createdAtMs = 1_000, updatedAtMs = 2_000))

        // When: the rebuilt one is resumed, its local file checked and its slot granted
        rebuilt.step(TransferEvent.Bound(testContext()))
        rebuilt.step(resume)
        rebuilt.step(TransferEvent.DestinationChecked)
        val request = rebuilt.grant(1)

        // Then: every record carries the range; the rebuild asks for bytes 500 to 1,099, pinned, the range's 1,000
        // bytes its limit (§5.14)
        writes.map { it.record.range } shouldBe listOf(range, range)
        writes.last().record.bytesTransferred shouldBe 400
        request.range shouldBe S3ByteRange.Closed(500, 1_099)
        request.ifMatch shouldBe ETAG_1
        rebuilt.started?.limit shouldBe 1_000
    }

    @Test
    fun `an accelerated download's records keep acceleration and its range, and its rebuild asks with them`() {
        // Given: an accelerated download from byte 1,000 of a 2,000-byte object, paused after 400 bytes, as Swift's
        // testAPausedDownloadsRecordKeepsItsResumeDataAndPinnedETag pauses it
        val range = S3ByteRange.From(1_000)
        val driver = Driver(range, accelerate = true)
        val writes = mutableListOf<TransferAction.Persist>()
        writes += driver.step(TransferEvent.Start).persisted()
        writes += driver.step(TransferEvent.Resolved("public/video.mp4")).persisted()
        driver.step(TransferEvent.DestinationChecked)
        driver.step(TransferEvent.Saved(WriteReason.KEY_RESOLVED))
        val first = driver.grant(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), partialObject(1_000, 1_999, 2_000)))
        driver.step(TransferEvent.SpaceChecked(Long.MAX_VALUE))
        driver.step(TransferEvent.Progress(driver.tag(1), 400))
        writes += driver.step(pause).persisted()
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))
        writes += driver.step(TransferEvent.Checkpointed(driver.tag(2), 400)).persisted()

        // When: its last record is rebuilt, bound and resumed, its local file checked and its slot granted
        val rebuilt = rebuild(writes.last().record)
        rebuilt.step(TransferEvent.Bound(testContext()))
        rebuilt.step(resume)
        rebuilt.step(TransferEvent.DestinationChecked)
        val request = rebuilt.grant(1)

        // Then: both GetObjects go to the accelerate endpoint, the rebuilt one for the rest after 1,400 bytes, pinned;
        // every record, the first, the pause's and its checkpoint's, holds acceleration and the range
        first.target shouldBe ObjectTarget(photos, "public/video.mp4", accelerate = true)
        request.target shouldBe ObjectTarget(photos, "public/video.mp4", accelerate = true)
        request.range shouldBe S3ByteRange.From(1_400)
        request.ifMatch shouldBe ETAG_1
        writes.map { it.reason } shouldBe listOf(WriteReason.KEY_RESOLVED, WriteReason.PAUSED, WriteReason.CHECKPOINT)
        writes.forEach { write ->
            write.record.accelerate shouldBe true
            write.record.range shouldBe range
        }
    }

    @Test
    fun `only an unfinished file download's record with its local file and partial is rebuilt`() {
        // Given: records of other kinds, finished, and without a local file, its directory or a partial's name
        val unrebuildable = listOf(
            record(TransferStatus.IN_PROGRESS).copy(kind = TransferKind.UPLOAD_FILE),
            record(TransferStatus.COMPLETED),
            record(TransferStatus.CANCELLED),
            record(TransferStatus.IN_PROGRESS).copy(localPath = null),
            record(TransferStatus.IN_PROGRESS).copy(partialName = null),
            record(TransferStatus.IN_PROGRESS).copy(localPath = File("relative/video.mp4")),
            record(TransferStatus.IN_PROGRESS).copy(localPath = File("/"))
        )

        // When / Then: none is rebuilt; a waiting one is
        unrebuildable.forEach { withClue(it) { DownloadMachine.rebuilt(it, photos).shouldBeNull() } }
        DownloadMachine.rebuilt(record(TransferStatus.WAITING), photos)?.progress?.state shouldBe WAITING
    }

    @Test
    fun `a copy shares no file state with the machine`() {
        // Given: a running download, copied
        val driver = Driver().running(wholeObject(1_000), 400)
        val copy = driver.machine.deepCopy()

        // When: the copy is paused and its stopped attempt reports
        copy.transition(pause, MachineContext(0, 0, RetryPolicy(Random(1))))
        val copied = copy.transition(
            TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false),
            MachineContext(0, 0, RetryPolicy(Random(1)))
        )

        // Then: the copy checkpoints its 400 bytes; the machine still runs, its attempt in flight and no checkpoint of
        // its own: its bytes past 8 MiB are checkpointed, and a cancel stops its attempt before saving the end
        copied shouldBe listOf(TransferAction.Checkpoint(driver.tag(2), driver.destination.sink, 400))
        driver.progress.state shouldBe IN_PROGRESS
        copy.progress.state shouldBe PAUSED
        val mib = 1024L * 1024
        driver.step(TransferEvent.Progress(driver.tag(1), 8 * mib)) shouldBe
            listOf(TransferAction.Checkpoint(driver.tag(2), driver.destination.sink, 8 * mib))
        driver.step(cancel).first() shouldBe TransferAction.StopAttempt(driver.tag(1))
    }

    // A record of a file download of public/video.mp4 into [local] in [status], at [bytes] with [pin].
    private fun record(status: TransferStatus, bytes: Long = 0, pin: String? = ETAG_1, total: Long? = null) =
        TransferRecord(
            id = TransferId("rebuilt"),
            revision = 4,
            sequence = 2,
            kind = TransferKind.DOWNLOAD_FILE,
            status = status,
            key = "public/video.mp4",
            createdAtMs = 1_000,
            updatedAtMs = 2_000,
            localPath = local,
            partialName = DownloadDestination.partialName(local, TransferId("rebuilt")),
            pinnedETag = pin,
            bytesTransferred = bytes,
            totalBytes = total,
            resultETag = pin,
            resultSize = total
        )

    private fun rebuild(record: TransferRecord) =
        Driver(id = record.id, machine = checkNotNull(DownloadMachine.rebuilt(record, photos)))

    private fun identity(size: Long) = SourceIdentity(size, 0, 0, 1, 65_056, 0x81A4)

    // The partial file of the transfer that [record] describes.
    private val rebuiltPartial = File(local.parentFile, DownloadDestination.partialName(local, TransferId("rebuilt")))

    // What startup cleanup fails a stale transfer with (§5.18).
    private val stale = AmplifyS3TransferException("The transfer was left unfinished for too long.", "Start it again.")

    // What may come during a `moving` record's repair: a cancel, startup cleanup's failure, or a pause.
    private val meanwhile = listOf("a cancel" to cancel, "a failure" to TransferEvent.Fail(stale), "a pause" to pause)

    // A `moving` record of 1,000 bytes, rebuilt and given [steps] in order, [input] before the one at [at]: what the
    // input returned and the state shown after it, and what all the steps returned.
    private inner class Repair(val name: String, val input: TransferEvent, at: Int, steps: List<TransferEvent>) {
        val driver = rebuild(record(TransferStatus.MOVING, bytes = 1_000, pin = ETAG_1, total = 1_000))
        lateinit var answered: List<TransferAction>
        lateinit var shown: S3TransferState
        val actions: List<TransferAction> = steps.flatMapIndexed { index, step ->
            if (index == at) {
                answered = driver.step(input)
                shown = driver.progress.state
            }
            driver.step(step)
        }
    }

    // Each input of [meanwhile], before each of the first three of [steps] in turn.
    private fun repairs(vararg steps: TransferEvent): List<Repair> = meanwhile.flatMap { (name, input) ->
        List(3) { at -> Repair("$name before step $at", input, at, steps.toList()) }
    }
}
