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
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ByteRange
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
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.transport.ContentRange
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.header
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.wholeObject
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.random.Random
import kotlin.time.Instant
import org.junit.Test

/**
 * The download machine on its own, as Swift's DownloadMachineTests test theirs: its states, stale and late events,
 * the request each attempt sends, where a response's body goes, and its range rules. Engine tests run it end to end.
 */
class DownloadMachineTest {
    private val sink = DataSink()

    // Drives one machine by hand, at [now] on the monotonic clock.
    private inner class Driver(range: S3ByteRange? = null) {
        val id = TransferId.random()
        val machine = DownloadMachine(id, S3Path.fromString("public/video.mp4"), photos, false, range, sink)
        var now = 0L

        // The last attempt the machine started, as the effect gets it.
        var started: AttemptRequest.Get? = null

        fun step(event: TransferEvent): List<TransferAction> =
            machine.transition(event, MachineContext(now, 0, RetryPolicy(Random(1))))

        fun tag(attempt: Int) = AttemptTag(id, 0, attempt)

        val state: S3TransferState
            get() = machine.progress.state

        // Started, resolved and granted its [attempt]-th slot: the GetObject that attempt sends.
        fun running(attempt: Int = 1): GetRequest {
            if (attempt == 1) {
                step(TransferEvent.Start)
                step(TransferEvent.Resolved("public/video.mp4"))
            }
            val start = step(TransferEvent.SlotGranted(tag(attempt))).single()
            val get = start.shouldBeInstanceOf<TransferAction.StartAttempt>().request
                .shouldBeInstanceOf<AttemptRequest.Get>()
            started = get
            return get.request
        }

        // Paused, and its running [attempt] reported as stopped.
        fun paused(attempt: Int) {
            step(TransferEvent.Command(TransferCommand.PAUSE))
            step(TransferEvent.AttemptEnded(tag(attempt), AttemptOutcome.Interrupted, countable = false))
        }

        // Its first attempt ran, took [response] and [bytes] of its body, and was paused.
        fun pausedAfter(response: ObjectResponse, bytes: Long) = apply {
            running(1)
            step(TransferEvent.AttemptStarted(tag(1), response))
            step(TransferEvent.Progress(tag(1), bytes))
            paused(1)
        }
    }

    private fun get(response: ObjectResponse, bytes: Long) = AttemptOutcome.Get(GetOutcome(response, bytes))

    private val pause = TransferEvent.Command(TransferCommand.PAUSE)
    private val resume = TransferEvent.Command(TransferCommand.RESUME)

    @Test
    fun `the state is waiting until an attempt runs, paused while paused, in progress while an attempt runs`() {
        // Given: a download of a 1,000-byte object
        val driver = Driver()
        val states = mutableListOf(driver.state)

        // When: it starts, resolves its key, waits for and gets its slot, takes its response, is paused, resumed,
        // given its slot again, and gets the rest
        driver.step(TransferEvent.Start)
        states += driver.state
        driver.step(TransferEvent.Resolved("public/video.mp4")) shouldBe listOf(TransferAction.WantSlot(driver.tag(1)))
        states += driver.state
        driver.running(1)
        states += driver.state
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 400))
        driver.step(TransferEvent.Command(TransferCommand.PAUSE))
        states += driver.state
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, countable = false))
        states += driver.state
        driver.step(TransferEvent.Command(TransferCommand.RESUME))
        states += driver.state
        driver.running(2)
        states += driver.state
        driver.step(TransferEvent.AttemptStarted(driver.tag(2), partialObject(400, 999, 1_000)))
        driver.step(TransferEvent.Progress(driver.tag(2), 100))
        val resumedBody = driver.machine.progress
        driver.step(TransferEvent.AttemptEnded(driver.tag(2), get(partialObject(400, 999, 1_000), 600), true))
        states += driver.state

        // Then: waiting with no attempt and for a slot, in progress while one runs, before its response too, paused
        // from the pause, and in progress while the sink cuts its array to the data; the resumed attempt's bytes count
        // from where its body goes
        states shouldBe
            listOf(WAITING, WAITING, WAITING, IN_PROGRESS, PAUSED, PAUSED, WAITING, IN_PROGRESS, IN_PROGRESS)
        resumedBody shouldBe S3TransferProgress(500, 1_000, IN_PROGRESS)
        driver.machine.progress shouldBe S3TransferProgress(1_000, 1_000, IN_PROGRESS)
    }

    @Test
    fun `a resumed attempt asks for the rest with If-Match on the pin, a first one for the range as given`() {
        // Given: downloads of a whole object, of a closed range and of a range from an offset
        listOf(
            null to listOf(null, S3ByteRange.From(300)),
            S3ByteRange.Closed(1_000, 1_999) to
                listOf(S3ByteRange.Closed(1_000, 1_999), S3ByteRange.Closed(1_300, 1_999)),
            S3ByteRange.From(4_000) to listOf(S3ByteRange.From(4_000), S3ByteRange.From(4_300))
        ).forEach { (range, expected) ->
            val driver = Driver(range)
            val response = when (range) {
                null -> wholeObject(1_000)
                is S3ByteRange.Closed -> partialObject(1_000, 1_999, 9_000)
                is S3ByteRange.From -> partialObject(4_000, 8_999, 9_000)
            }
            val limit = when (range) {
                null -> null
                is S3ByteRange.Closed -> 1_000L
                is S3ByteRange.From -> 5_000L
            }

            // When: the first attempt takes its response and 300 bytes, is paused, and resumed
            val requests = mutableListOf(driver.running(1))
            val gets = mutableListOf(checkNotNull(driver.started))
            driver.step(TransferEvent.AttemptStarted(driver.tag(1), response))
            driver.step(TransferEvent.Progress(driver.tag(1), 300))
            driver.step(TransferEvent.Command(TransferCommand.PAUSE))
            driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, countable = false))
            driver.step(TransferEvent.Command(TransferCommand.RESUME))
            requests += driver.running(2)
            gets += checkNotNull(driver.started)

            // Then: the first asked for the range as given, without If-Match; the second for what follows the 300
            // bytes kept, inside the range, with If-Match on the first response's ETag. Each tells its sink the bytes it
            // kept, the size it asked for, whether the transfer asks for no range, which places a whole 200, and the
            // most bytes a resumed range holds: a closed range's size, or the size the first 206 gave for an offset
            withClue(range) {
                requests.map { it.range } shouldBe expected
                requests.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
                requests.map { it.target.key } shouldBe listOf("public/video.mp4", "public/video.mp4")
                gets.map { it.from } shouldBe listOf(0L, 300L)
                gets.map { it.expected } shouldBe expected.map { it?.size }
                gets.map { it.wholeObject } shouldBe listOf(range == null, range == null)
                gets.map { it.limit } shouldBe listOf(null, limit)
                gets.forEach { it.sink shouldBeSameInstanceAs sink }
            }
        }
    }

    @Test
    fun `with no ETag to pin, a resume asks for the range again from its first byte`() {
        // Given: a download whose first response has no ETag, as an endpoint other than S3 may send
        val driver = Driver(S3ByteRange.Closed(100, 199))
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), partialObject(100, 199, 1_000, eTag = null)))
        driver.step(TransferEvent.Progress(driver.tag(1), 50))

        // When: it is paused and resumed
        driver.step(TransferEvent.Command(TransferCommand.PAUSE))
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, countable = false))
        driver.step(TransferEvent.Command(TransferCommand.RESUME))
        val second = driver.running(2)

        // Then: the bytes kept can't be checked against a version, so it asks for the whole range again, with no
        // If-Match, and its progress doesn't fall (T9)
        second.range shouldBe S3ByteRange.Closed(100, 199)
        second.ifMatch.shouldBeNull()
        driver.machine.progress.transferredBytes shouldBe 50
    }

    @Test
    fun `events of an earlier attempt are ignored`() {
        // Given: a download whose first attempt was paused and reported, and whose second runs, its response taken
        val driver = Driver().pausedAfter(wholeObject(1_000), 200)
        driver.step(resume)
        driver.running(2)
        driver.step(TransferEvent.AttemptStarted(driver.tag(2), partialObject(200, 999, 1_000)))
        val before = driver.machine.progress

        // When: the first attempt's response, progress, end, grant and checkpoint come late (T5); then the second's
        // body is in, and the first's checkpoint comes again while the sink cuts its array
        val late = listOf(
            TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)),
            TransferEvent.Progress(driver.tag(1), 900),
            TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(1_000), 1_000), countable = true),
            TransferEvent.SlotGranted(driver.tag(1)),
            TransferEvent.Checkpointed(driver.tag(1), 1_000),
            TransferEvent.CheckpointFailed(driver.tag(1), AmplifyS3ValidationException("late", "late"))
        ).flatMap { driver.step(it) }
        val afterLate = driver.machine.progress
        val finishing = driver.step(
            TransferEvent.AttemptEnded(driver.tag(2), get(partialObject(200, 999, 1_000), 800), countable = true)
        )
        val whileFinishing = listOf(
            TransferEvent.Checkpointed(driver.tag(1), 1_000),
            TransferEvent.CheckpointFailed(driver.tag(1), AmplifyS3ValidationException("late", "late"))
        ).flatMap { driver.step(it) }

        // Then: none changes it, and none asks for anything; the second attempt's own end finishes the data
        late.shouldBeEmpty()
        afterLate shouldBe before
        finishing shouldBe listOf(TransferAction.Checkpoint(driver.tag(2), sink, 1_000))
        whileFinishing.shouldBeEmpty()
        driver.state shouldBe IN_PROGRESS
    }

    @Test
    fun `a finished machine absorbs every event`() {
        // Given: a download that was cancelled while it ran
        val driver = Driver()
        driver.running(1)
        val cancel = driver.step(TransferEvent.Command(TransferCommand.CANCEL)).single()
        cancel.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Failure<*>>()
            .error.shouldBeInstanceOf<AmplifyS3CancelledException>()

        // When: every kind of event comes after (T1, T2)
        val after = listOf(
            TransferEvent.Start,
            TransferEvent.Command(TransferCommand.RESUME),
            TransferEvent.Command(TransferCommand.CANCEL),
            TransferEvent.Resolved("public/other.mp4"),
            TransferEvent.SlotGranted(driver.tag(1)),
            TransferEvent.AttemptStarted(driver.tag(1), wholeObject(10)),
            TransferEvent.Progress(driver.tag(1), 10),
            TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(10), 10), countable = true),
            TransferEvent.Checkpointed(driver.tag(1), 10),
            TransferEvent.Due,
            TransferEvent.Fail(AmplifyS3ValidationException("after", "after"))
        ).flatMap { driver.step(it) }

        // Then: it asks for nothing, and stays cancelled
        after.shouldBeEmpty()
        driver.state shouldBe CANCELLED
    }

    @Test
    fun `a resume while a stopped attempt reports starts the next attempt only after its report`() {
        // Given: a running download that took 300 bytes
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 300))

        // When: it is paused, which stops the attempt, then resumed before the attempt reports
        val paused = driver.step(TransferEvent.Command(TransferCommand.PAUSE))
        val stateWhilePaused = driver.state
        val resumed = driver.step(TransferEvent.Command(TransferCommand.RESUME))
        val stateWhileStopping = driver.state
        val reported = driver.step(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false))

        // Then: the pause stopped the attempt, whose result still comes (T6), the resume was kept, and the next
        // attempt wanted its slot only once the stopped one reported (§5.13, G10)
        paused shouldBe listOf(TransferAction.StopAttempt(driver.tag(1)))
        stateWhilePaused shouldBe PAUSED
        resumed.shouldBeEmpty()
        stateWhileStopping shouldBe WAITING
        reported shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        driver.running(2).range shouldBe S3ByteRange.From(300)
    }

    @Test
    fun `a stopped attempt's 2xx wins over the pause`() {
        // Given: a download paused while its body's last bytes were being copied
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 900))
        driver.step(TransferEvent.Command(TransferCommand.PAUSE))

        // When: the stopped attempt reports its 2xx, its body all copied (T7)
        val reported = driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(1_000), 1_000), false))

        // Then: the pause is a no-op: the data is finished, its sink's array cut to the 1,000 bytes
        reported shouldBe listOf(TransferAction.Checkpoint(driver.tag(1), sink, 1_000))
        driver.state shouldBe IN_PROGRESS
    }

    @Test
    fun `a paused attempt's own 2xx is taken only if it is of the pinned version and holds the range`() {
        // Given: downloads of a 1,000-byte object pinned to "etag-1", whose second attempt, asking for bytes=400-, was
        // paused before its response reached the machine, as when the pause comes before the counter's post; one is
        // resumed again before its attempt reports
        fun pausedBeforeItsResponse() = Driver().pausedAfter(wholeObject(1_000), 400).apply {
            step(resume)
            running(2)
            step(pause)
        }
        val pinned = pausedBeforeItsResponse()
        val misplaced = pausedBeforeItsResponse()
        val changed = pausedBeforeItsResponse()
        val resumed = pausedBeforeItsResponse().apply { step(resume) }

        // When: each stopped attempt reports a 2xx that came anyway (T7): the pinned object's whole 200, as an endpoint
        // that ignores Range sends; a 206 from another byte; another version's 206; and the 200 to the one resumed
        val whole = wholeObject(1_000, lastModifiedMs = 1_792_567_680_000)
        val taken = pinned.step(TransferEvent.AttemptEnded(pinned.tag(2), get(whole, 1_000), false))
        val notTaken = misplaced.step(
            TransferEvent.AttemptEnded(misplaced.tag(2), get(partialObject(350, 999, 1_000), 650), false)
        )
        val otherVersion = changed.step(
            TransferEvent.AttemptEnded(changed.tag(2), get(partialObject(400, 999, 1_000, eTag = ETAG_2), 600), false)
        )
        val takenSinceResumed = resumed.step(TransferEvent.AttemptEnded(resumed.tag(2), get(whole, 1_000), false))

        // Then: the pinned 200 is taken where its body went, from the object's byte 0, so the data is its 1,000 bytes
        // and the item its own; the other two leave their downloads paused, and each resume asks for the object again
        // from its first byte, pinned after the misplaced 206 but not after the other version's; the one resumed since
        // is taken too
        taken shouldBe listOf(TransferAction.Checkpoint(pinned.tag(2), sink, 1_000))
        sink.reserve(1_000)
        sink.write(0, ByteArray(1_000), 0, 1_000)
        sink.force()
        val finish = pinned.step(TransferEvent.Checkpointed(pinned.tag(2), 1_000)).single()
        finish.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Success<TransferValue>>()
            .data.shouldBeInstanceOf<TransferValue.Data>().result.item.lastModified shouldBe
            Instant.parse("2026-10-21T07:28:00Z")
        listOf(notTaken, otherVersion).forEach { it.shouldBeEmpty() }
        listOf(misplaced, changed).forEach { it.state shouldBe PAUSED }
        misplaced.step(resume) shouldBe listOf(TransferAction.WantSlot(misplaced.tag(3)))
        misplaced.running(3).let { it.range to it.ifMatch } shouldBe (null to ETAG_1)
        changed.step(resume) shouldBe listOf(TransferAction.WantSlot(changed.tag(3)))
        changed.running(3).let { it.range to it.ifMatch } shouldBe (null to null)
        takenSinceResumed shouldBe listOf(TransferAction.Checkpoint(resumed.tag(2), sink, 1_000))
    }

    @Test
    fun `a stopped first attempt's 2xx that isn't its range leaves the download paused`() {
        // Given: downloads of a whole 1,000-byte object paused while their first attempt ran, one before its response
        // reached the machine and one after it was taken, as a running attempt takes any 2xx of a whole object, and a
        // third before its response; and downloads of bytes 100 to 199 paused the same way
        val part = partialObject(0, 499, 1_000)
        val range = S3ByteRange.Closed(100, 199)
        val untaken = Driver()
        untaken.running(1)
        val taken = Driver()
        taken.running(1)
        taken.step(TransferEvent.AttemptStarted(taken.tag(1), part)).shouldBeEmpty()
        val cut = Driver()
        cut.running(1)
        val short = Driver(range)
        short.running(1)
        short.step(TransferEvent.AttemptStarted(short.tag(1), partialObject(100, 199, 1_000))).shouldBeEmpty()
        val ignored = Driver(range)
        ignored.running(1)
        val drivers = listOf(untaken, taken, cut, short, ignored)
        drivers.forEach { it.step(pause) }

        // When: each stopped attempt reports a 2xx that came anyway (T7): the 206 of bytes 0 to 499 with its 500 bytes,
        // twice; a 206 of every byte, without a Content-Length, whose body ends after 600 of its 1,000 bytes; the
        // range's 206 whose body ends after 50 of its 100 bytes; and an endpoint's 200 of the whole object; then each
        // is resumed
        val unsized = partialObject(0, 999, 1_000).copy(contentLength = null)
        val reports = listOf(
            untaken.step(TransferEvent.AttemptEnded(untaken.tag(1), get(part, 500), false)),
            taken.step(TransferEvent.AttemptEnded(taken.tag(1), get(part, 500), false)),
            cut.step(TransferEvent.AttemptEnded(cut.tag(1), get(unsized, 600), false)),
            short.step(TransferEvent.AttemptEnded(short.tag(1), get(partialObject(100, 199, 1_000), 50), false)),
            ignored.step(TransferEvent.AttemptEnded(ignored.tag(1), get(wholeObject(1_000), 1_000), false))
        )
        val states = drivers.map { it.state }
        val resumes = drivers.map { it.step(resume) }

        // Then: as Swift's pausedTaskFinished takes a paused task's own 2xx only if it holds the range, a whole
        // object's only if its file is as long as the response says, none is taken and none fails its download, which
        // stays paused; each resume asks for the range again from its first byte, with If-Match on the 2xx's ETag, as
        // Swift's pause pins its response's
        reports.forEach { it.shouldBeEmpty() }
        states shouldBe List(5) { PAUSED }
        resumes shouldBe drivers.map { listOf(TransferAction.WantSlot(it.tag(2))) }
        drivers.map { it.running(2).let { request -> request.range to request.ifMatch } } shouldBe
            listOf(null to ETAG_1, null to ETAG_1, null to ETAG_1, range to ETAG_1, range to ETAG_1)
    }

    @Test
    fun `a stopped first attempt's 2xx that isn't its range starts the next attempt after a resume meanwhile`() {
        // Given: a download of a whole 1,000-byte object paused, then resumed, while its first attempt ran, before its
        // response reached the machine
        val driver = Driver()
        driver.running(1)
        driver.step(pause)
        driver.step(resume)

        // When: the stopped attempt reports a 2xx that came anyway (T7), a 206 of bytes 0 to 499 with its 500 bytes
        val reported = driver.step(
            TransferEvent.AttemptEnded(driver.tag(1), get(partialObject(0, 499, 1_000), 500), countable = false)
        )

        // Then: it isn't taken, and the download goes on, as Swift's taskPaused begins the next attempt after a resume:
        // the next attempt waits for its slot and asks for the object again from its first byte, with If-Match on the
        // 2xx's ETag
        reported shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        driver.state shouldBe WAITING
        driver.running(2).let { it.range to it.ifMatch } shouldBe (null to ETAG_1)
    }

    @Test
    fun `a pause while a stopped attempt reports is kept, after a resume and during a restart's stop`() {
        // Given: a running download that took 300 bytes; and two whose resumed attempt, from those 300 bytes, a 206 from
        // another byte or one of another version answers, which stops it to start the range again
        val again = Driver()
        again.running(1)
        again.step(TransferEvent.AttemptStarted(again.tag(1), wholeObject(1_000)))
        again.step(TransferEvent.Progress(again.tag(1), 300))
        fun restarting(response: ObjectResponse) = Driver().pausedAfter(wholeObject(1_000), 300).apply {
            step(resume)
            running(2)
            step(TransferEvent.AttemptStarted(tag(2), response)) shouldBe listOf(TransferAction.StopAttempt(tag(2)))
        }
        val misplaced = restarting(partialObject(250, 999, 1_000))
        val changed = restarting(partialObject(300, 999, 1_000, eTag = ETAG_2))

        // When: the first is paused, resumed and paused again before its attempt reports, and the others are paused
        // while their attempts stop; then each attempt reports
        listOf(pause, resume, pause).forEach { again.step(it) }
        val shown = again.state
        val reported = again.step(TransferEvent.AttemptEnded(again.tag(1), AttemptOutcome.Interrupted, false))
        val restarts = listOf(misplaced, changed).map { driver ->
            driver.step(pause)
            driver.state to driver.step(TransferEvent.AttemptEnded(driver.tag(2), AttemptOutcome.Interrupted, false))
        }

        // Then: each shows paused and stays paused, asking for nothing; each resume then wants its next slot, the
        // first's from the 300 bytes kept, the others' from the object's first byte, pinned unless it changed
        shown shouldBe PAUSED
        reported.shouldBeEmpty()
        restarts shouldBe listOf(PAUSED to emptyList(), PAUSED to emptyList())
        listOf(again, misplaced, changed).forEach { it.state shouldBe PAUSED }
        again.step(resume) shouldBe listOf(TransferAction.WantSlot(again.tag(2)))
        again.running(2).range shouldBe S3ByteRange.From(300)
        misplaced.step(resume) shouldBe listOf(TransferAction.WantSlot(misplaced.tag(3)))
        misplaced.running(3).let { it.range to it.ifMatch } shouldBe (null to ETAG_1)
        changed.step(resume) shouldBe listOf(TransferAction.WantSlot(changed.tag(3)))
        changed.running(3).let { it.range to it.ifMatch } shouldBe (null to null)
    }

    @Test
    fun `a pause while waiting for a slot gives the want up, and the resume wants one again`() {
        // Given: a download whose key resolved, waiting for its first slot
        val driver = Driver()
        driver.step(TransferEvent.Start)
        driver.step(TransferEvent.Resolved("public/video.mp4")) shouldBe listOf(TransferAction.WantSlot(driver.tag(1)))

        // When: it is paused, the grant of its old want comes late, and it is resumed
        val paused = driver.step(pause)
        val shown = driver.state
        val lateGrant = driver.step(TransferEvent.SlotGranted(driver.tag(1)))
        val resumed = driver.step(resume)

        // Then: the pause cancelled the want and shows the download paused, the late grant starts nothing, and the
        // resume wants a slot for the next attempt, which asks for the whole object
        paused shouldBe listOf(TransferAction.CancelAttempt(driver.tag(1)))
        shown shouldBe PAUSED
        lateGrant.shouldBeEmpty()
        resumed shouldBe listOf(TransferAction.WantSlot(driver.tag(2)))
        driver.running(2).range.shouldBeNull()
    }

    @Test
    fun `a failure with no response that isn't countable waits to retry from the bytes kept, and never fails`() {
        // Given: a download of a 1,000-byte object whose first attempt took its 200 and 400 bytes
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 400))

        // When: it and its next four attempts time out with no response, one more than the 1 + 3 attempts the budget
        // counts, none countable, as an attempt that runs hidden or across a grant or network change isn't (G2)
        val ended = mutableListOf<List<TransferAction>>()
        val states = mutableListOf<S3TransferState>()
        val deadlines = mutableListOf<Long?>()
        val wants = mutableListOf<List<TransferAction>>()
        val retries = mutableListOf<GetRequest>()
        for (attempt in 1..5) {
            if (attempt > 1) {
                driver.now = driver.machine.deadline ?: break
                wants += driver.step(TransferEvent.Due)
                retries += driver.running(attempt)
            }
            val timedOut = AttemptOutcome.Failed(socketTimeout())
            ended += driver.step(TransferEvent.AttemptEnded(driver.tag(attempt), timedOut, countable = false))
            states += driver.state
            deadlines += driver.machine.deadline
        }

        // Then: each failure only waits to retry, none fails the download, and each retry wants its slot and asks for
        // the bytes after the 400 kept, with If-Match on the pin
        ended shouldBe List(5) { emptyList() }
        states shouldBe List(5) { WAITING }
        deadlines.count { it != null } shouldBe 5
        wants shouldBe (2..5).map { listOf(TransferAction.WantSlot(driver.tag(it))) }
        retries.map { it.range to it.ifMatch } shouldBe List(4) { S3ByteRange.From(400) to ETAG_1 }
    }

    @Test
    fun `a gate change of any kind leaves a running GetObject alone, as no watchdog runs for a download`() {
        // Given: a download of a 1,000-byte object whose first attempt took its 200 and 400 bytes
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 400))

        // When: the coordinator tells it that the run gate closed under its GetObject, opened again, and that the
        // network's and the grant's epochs grew under an open gate (§5.8)
        val changed = GateChange.entries.map { driver.step(TransferEvent.GateChanged(it)) }

        // Then: it asks for nothing and arms no deadline, as only an upload's watchdog follows the gate (§5.19); its
        // attempt runs on, and the 2xx it then returns finishes the data
        changed shouldBe List(GateChange.entries.size) { emptyList() }
        driver.machine.deadline.shouldBeNull()
        driver.machine.progress shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
        driver.step(TransferEvent.Progress(driver.tag(1), 1_000))
        val returned = TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(1_000), 1_000), countable = false)
        driver.step(returned) shouldBe listOf(TransferAction.Checkpoint(driver.tag(1), sink, 1_000))
    }

    @Test
    fun `a block's cut asks for the rest again at once, never counted, and leaves the budget as it was`() {
        // Given: a download of a 1,000-byte object whose first attempt took its 200 and 400 bytes, then failed with no
        // response, counted, as did the next two: three of the 1 + 3 attempts its budget counts
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 400))
        val timedOut = AttemptOutcome.Failed(socketTimeout())
        for (attempt in 1..3) {
            if (attempt > 1) {
                driver.now = checkNotNull(driver.machine.deadline)
                driver.step(TransferEvent.Due)
                driver.running(attempt)
            }
            driver.step(TransferEvent.AttemptEnded(driver.tag(attempt), timedOut, countable = true))
        }
        driver.now = checkNotNull(driver.machine.deadline)
        driver.step(TransferEvent.Due)

        // When: the coordinator cuts each of its next five attempts short, the network having been blocked for 2 s,
        // and each ends as a cut attempt does: failed with the cut's interruption, not countable (§5.8 rule 2)
        val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())
        val retries = mutableListOf<GetRequest>()
        val ended = mutableListOf<List<TransferAction>>()
        val deadlines = mutableListOf<Long?>()
        for (attempt in 4..8) {
            retries += driver.running(attempt)
            ended += driver.step(TransferEvent.AttemptEnded(driver.tag(attempt), cut, countable = false))
            deadlines += driver.machine.deadline
        }

        // Then: each wants its slot again at once, with no backoff, for the closed gate to hold; each asked for the
        // bytes after the 400 kept, with If-Match on the pin
        ended shouldBe (5..9).map { listOf(TransferAction.WantSlot(driver.tag(it))) }
        deadlines shouldBe List(5) { null }
        retries.map { it.range to it.ifMatch } shouldBe List(5) { S3ByteRange.From(400) to ETAG_1 }
        driver.state shouldBe WAITING

        // When: its next attempt fails with no response, counted
        driver.running(9)
        val last = driver.step(TransferEvent.AttemptEnded(driver.tag(9), timedOut, countable = true)).single()

        // Then: it is the budget's fourth counted failure, which fails the download, as it would have with no cut
        last.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Failure<*>>()
        driver.state shouldBe FAILED
    }

    @Test
    fun `a resume or retry that holds every byte of the pinned version asks for nothing, and the data is finished`() {
        // Given: downloads of bytes 0 to 999 of a 50,000-byte object and of a whole 1,000-byte object, each paused after
        // its last byte was counted but before its call returned; one whose attempt then failed, its retry due; one
        // whose 200 gave no size; a range whose body ran past what its 206 said; and a whole object whose first
        // attempt took a 206 of bytes 0 to 499 of it, as Swift's does, and counted all 500
        val ranged = Driver(S3ByteRange.Closed(0, 999)).pausedAfter(partialObject(0, 999, 50_000), 1_000)
        val whole = Driver().pausedAfter(wholeObject(1_000), 1_000)
        val retried = Driver()
        retried.running(1)
        retried.step(TransferEvent.AttemptStarted(retried.tag(1), wholeObject(1_000)))
        retried.step(TransferEvent.Progress(retried.tag(1), 1_000))
        retried.step(TransferEvent.AttemptEnded(retried.tag(1), AttemptOutcome.Failed(socketTimeout()), true))
        val unsized = Driver().pausedAfter(wholeObject(1_000, contentLength = null), 1_000)
        val longer = Driver(S3ByteRange.Closed(0, 999)).pausedAfter(partialObject(0, 999, 50_000), 1_200)
        val part = Driver().pausedAfter(partialObject(0, 499, 1_000), 500)

        // When: each is resumed, or its retry is due
        val resumes = listOf(ranged, whole).map { it.step(resume) }
        retried.now = checkNotNull(retried.machine.deadline)
        val retry = retried.step(TransferEvent.Due)
        val unsizedResume = unsized.step(resume)
        val longerResume = longer.step(resume)
        val partResume = part.step(resume)

        // Then: the range and the object, whose every byte is kept, send no GetObject, which could only ask past their
        // end, as the retry doesn't: each is finished at its 1,000 bytes. With no size to check, the next attempt asks
        // past the end, for S3 to answer; more bytes than the response said start the range again, still pinned; and
        // the part, which doesn't hold the object as a paused attempt's 2xx must, isn't every byte: its resume asks for
        // the rest, pinned, as Swift's resume data does
        resumes shouldBe listOf(
            listOf(TransferAction.Checkpoint(ranged.tag(2), sink, 1_000)),
            listOf(TransferAction.Checkpoint(whole.tag(2), sink, 1_000))
        )
        ranged.state shouldBe IN_PROGRESS
        retry shouldBe listOf(TransferAction.Checkpoint(retried.tag(2), sink, 1_000))
        unsizedResume shouldBe listOf(TransferAction.WantSlot(unsized.tag(2)))
        unsized.running(2).range shouldBe S3ByteRange.From(1_000)
        longerResume shouldBe listOf(TransferAction.WantSlot(longer.tag(2)))
        longer.running(2).let { it.range to it.ifMatch } shouldBe (S3ByteRange.Closed(0, 999) to ETAG_1)
        partResume shouldBe listOf(TransferAction.WantSlot(part.tag(2)))
        part.running(2).let { it.range to it.ifMatch } shouldBe (S3ByteRange.From(500) to ETAG_1)

        // and the range's data is the sink's array once the sink has cut it
        val data = ByteArray(1_000) { it.toByte() }
        sink.reserve(1_000)
        sink.write(0, data, 0, 1_000)
        sink.force()
        val finish = ranged.step(TransferEvent.Checkpointed(ranged.tag(2), 1_000)).single()
        finish.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Success<TransferValue>>()
            .data.shouldBeInstanceOf<TransferValue.Data>().result.data shouldBe data
        ranged.machine.progress shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `a 2xx whose body isn't as long as its Content-Range says isn't the range, if a range was asked`() {
        // Given: a download of bytes 100 to 199 whose 206 gives its length by Content-Range alone, as a chunked or h2
        // response does; and a whole download resumed after 400 bytes, whose 206 does the same
        val first = Driver(S3ByteRange.Closed(100, 199))
        first.running(1)
        val chunked = partialObject(100, 199, 1_000).copy(contentLength = null)
        first.step(TransferEvent.AttemptStarted(first.tag(1), chunked))
        val resumed = Driver().pausedAfter(wholeObject(1_000), 400)
        resumed.step(resume)
        resumed.running(2)
        val rest = partialObject(400, 999, 1_000).copy(contentLength = null)
        resumed.step(TransferEvent.AttemptStarted(resumed.tag(2), rest))

        // When: the first's body ends cleanly after 60 of its 100 bytes, and the resumed one's after 700 of its 600
        val short = first.step(TransferEvent.AttemptEnded(first.tag(1), get(chunked, 60), countable = true)).single()
        val long = resumed.step(TransferEvent.AttemptEnded(resumed.tag(2), get(rest, 700), countable = true))

        // Then: as Swift's holdsBytes has it, the first fails as not the range, with its status; the resumed one asks
        // for the object again from its first byte, uncounted, still pinned
        val error = short.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Failure<*>>()
            .error.shouldBeInstanceOf<AmplifyS3ServiceException>()
        error.message shouldBe "The response is not the byte range asked for. S3 returned HTTP 206."
        error.statusCode shouldBe 206
        long shouldBe listOf(TransferAction.WantSlot(resumed.tag(3)))
        resumed.running(3).let { it.range to it.ifMatch } shouldBe (null to ETAG_1)
    }

    @Test
    fun `a whole download's first attempt takes any 2xx, as Swift's does`() {
        // Given: downloads of a whole 1,000-byte object, whose first attempts an endpoint answers with part of it: a
        // 206 of bytes 0 to 499, and a 206 of every byte without a Content-Length
        val part = partialObject(0, 499, 1_000)
        val unsized = partialObject(0, 999, 1_000).copy(contentLength = null)
        val short = Driver()
        short.running(1)
        val cut = Driver()
        cut.running(1)

        // When: each takes its response, and its body ends cleanly, after the part's 500 bytes and after 600 of the
        // other's 1,000; then the sink is cut to the part's bytes
        val responses = listOf(
            short.step(TransferEvent.AttemptStarted(short.tag(1), part)),
            cut.step(TransferEvent.AttemptStarted(cut.tag(1), unsized))
        )
        val shortEnd = short.step(TransferEvent.AttemptEnded(short.tag(1), get(part, 500), countable = true))
        val cutEnd = cut.step(TransferEvent.AttemptEnded(cut.tag(1), get(unsized, 600), countable = true))
        val data = ByteArray(500) { it.toByte() }
        sink.reserve(500)
        sink.write(0, data, 0, 500)
        sink.force()
        val finish = short.step(TransferEvent.Checkpointed(short.tag(1), 500)).single()

        // Then: as Swift reads a new download's file without a range unchecked, each body is the data from the object's
        // byte 0: the part's 500 bytes, its item with the whole object's size and 500 of 500 at the end, and the
        // other's 600 bytes
        responses.forEach { it.shouldBeEmpty() }
        shortEnd shouldBe listOf(TransferAction.Checkpoint(short.tag(1), sink, 500))
        cutEnd shouldBe listOf(TransferAction.Checkpoint(cut.tag(1), sink, 600))
        val result = finish.shouldBeInstanceOf<TransferAction.Finish>().outcome
            .shouldBeInstanceOf<Result.Success<TransferValue>>().data.shouldBeInstanceOf<TransferValue.Data>().result
        result.data shouldBe data
        result.item.size shouldBe 1_000
        short.machine.progress shouldBe S3TransferProgress(500, 500, COMPLETED)
    }

    @Test
    fun `a resumed 206 without Content-Range is taken where it was asked`() {
        // Given: downloads of a whole 1,000-byte object paused after 400 bytes and resumed, whose 206 to bytes=400- has
        // no Content-Range; one is paused again before that 206 reaches the machine; and a download of bytes 0 to 999
        // whose first 206 has none either
        val rest = partialObject(400, 999, 1_000).copy(contentRange = null)
        fun resumed() = Driver().pausedAfter(wholeObject(1_000), 400).apply {
            step(resume)
            running(2)
        }
        val running = resumed()
        val stopped = resumed()
        stopped.step(pause)
        val unranged = partialObject(0, 999, 1_000).copy(contentRange = null)
        val first = Driver(S3ByteRange.Closed(0, 999))
        first.running(1)

        // When: the running one takes the 206 and its 600 bytes, and the stopped one reports them (T7); the first
        // attempt's body ends cleanly after 600 of the 1,000 bytes its Content-Length says
        val taken = running.step(TransferEvent.AttemptStarted(running.tag(2), rest))
        val runningEnd = running.step(TransferEvent.AttemptEnded(running.tag(2), get(rest, 600), countable = true))
        val stoppedEnd = stopped.step(TransferEvent.AttemptEnded(stopped.tag(2), get(rest, 600), countable = false))
        first.step(TransferEvent.AttemptStarted(first.tag(1), unranged)).shouldBeEmpty()
        val firstEnd = first.step(TransferEvent.AttemptEnded(first.tag(1), get(unranged, 600), countable = true))

        // Then: as Swift's holdsBytes takes a response that says too little to check, each resumed body is taken where
        // it was asked, after the 400 bytes kept, so the data is the object's 1,000 bytes; and its length isn't
        // checked either, so the first attempt's data is its 600 bytes
        taken.shouldBeEmpty()
        runningEnd shouldBe listOf(TransferAction.Checkpoint(running.tag(2), sink, 1_000))
        stoppedEnd shouldBe listOf(TransferAction.Checkpoint(stopped.tag(2), sink, 1_000))
        firstEnd shouldBe listOf(TransferAction.Checkpoint(first.tag(1), sink, 600))
    }

    @Test
    fun `a resumed range's 206 whose body would take it past the range starts the range again, still pinned`() {
        // Given: downloads of bytes 0 to 999, and from byte 0, of a 1,000-byte object, paused after 400 bytes and
        // resumed; and 206s to their bytes=400- without Content-Range, whose Content-Length is the rest's 600 bytes,
        // 601 or 5,000, and a 206 of bytes 400 to 5,399 of an object of unknown size
        val rest = partialObject(400, 999, 1_000).copy(contentRange = null)
        val responses = listOf(
            rest,
            rest.copy(contentLength = 601),
            rest.copy(contentLength = 5_000),
            partialObject(400, 5_399, null)
        )
        listOf(S3ByteRange.Closed(0, 999), S3ByteRange.From(0)).forEach { range ->
            val drivers = responses.map {
                Driver(range).pausedAfter(partialObject(0, 999, 1_000), 400).apply {
                    step(resume)
                    running(2)
                }
            }
            val limits = drivers.map { checkNotNull(it.started).limit }

            // When: each resumed attempt gets its response, and each one stopped then reports
            val atTheResponse = drivers.zip(responses) { driver, response ->
                driver.step(TransferEvent.AttemptStarted(driver.tag(2), response))
            }
            val shown = drivers.map { it.machine.progress }
            val stopped = drivers.drop(1)
            val reports = stopped.map {
                it.step(TransferEvent.AttemptEnded(it.tag(2), AttemptOutcome.Interrupted, countable = false))
            }

            // Then: each attempt told its sink the range's 1,000 bytes as its limit, a closed range's size or the size
            // its pinned 206 gave; as Swift cancels a resumed task that reports more than its resumedRangeLimit, the
            // rest is taken, and each that would take the range past it is stopped at its response, uncounted, and
            // the range asked for again from its first byte, still pinned, once its attempt has reported (G10)
            withClue(range) {
                limits shouldBe List(4) { 1_000L }
                atTheResponse shouldBe listOf(emptyList<TransferAction>()) +
                    stopped.map { listOf(TransferAction.StopAttempt(it.tag(2))) }
                shown shouldBe listOf(S3TransferProgress(400, 1_000, IN_PROGRESS)) +
                    List(3) { S3TransferProgress(400, 1_000, WAITING) }
                reports shouldBe stopped.map { listOf(TransferAction.WantSlot(it.tag(3))) }
                stopped.map { it.running(3).let { request -> request.range to request.ifMatch } } shouldBe
                    List(3) { range to ETAG_1 }
            }
        }
    }

    @Test
    fun `a pause while the data is finished asks for nothing, and a cancel then still ends it`() {
        // Given: a download whose body is all in, its sink cutting its array to the data
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(10)))
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(10), 10), countable = true))

        // When: it is paused, then resumed, then cancelled
        val paused = driver.step(TransferEvent.Command(TransferCommand.PAUSE))
        val stateAfterPause = driver.state
        val resumed = driver.step(TransferEvent.Command(TransferCommand.RESUME))
        val cancelled = driver.step(TransferEvent.Command(TransferCommand.CANCEL)).single()

        // Then: the pause and the resume ask for nothing and leave it in progress (T7), and the cancel ends it, as
        // Swift's cancel during its staged file's read does
        paused.shouldBeEmpty()
        resumed.shouldBeEmpty()
        stateAfterPause shouldBe IN_PROGRESS
        cancelled.shouldBeInstanceOf<TransferAction.Finish>().outcome.shouldBeInstanceOf<Result.Failure<*>>()
            .error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        driver.state shouldBe CANCELLED
    }

    @Test
    fun `a copy shares no state with its machine but the transfer's sink`() {
        // Given: a download that took 300 bytes of its response
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(1_000)))
        driver.step(TransferEvent.Progress(driver.tag(1), 300))

        // When: a copy is paused and its attempt ends, and another copy's attempts get S3's 503 until its retry budget
        // is spent
        val copy = driver.machine.deepCopy()
        val context = MachineContext(0, 0, RetryPolicy(Random(1)))
        copy.transition(TransferEvent.Command(TransferCommand.PAUSE), context)
        copy.transition(TransferEvent.AttemptEnded(driver.tag(1), AttemptOutcome.Interrupted, false), context)
        val spent = driver.machine.deepCopy()
        val unavailable = AttemptOutcome.Failed(s3Failure(503))
        var attempts = 1
        while (true) {
            spent.transition(TransferEvent.AttemptEnded(driver.tag(attempts), unavailable, countable = true), context)
            val due = spent.deadline ?: break
            spent.transition(TransferEvent.Due, MachineContext(due, 0, RetryPolicy(Random(1))))
            attempts += 1
            spent.transition(TransferEvent.SlotGranted(driver.tag(attempts)), context)
        }

        // Then: the copy is paused and the machine still runs; the machine's next event is its own, and its own 503
        // waits to retry, with a budget the copy's four attempts didn't spend
        copy.progress.state shouldBe PAUSED
        spent.progress.state shouldBe FAILED
        attempts shouldBe 4
        driver.state shouldBe IN_PROGRESS
        driver.step(TransferEvent.Progress(driver.tag(1), 500)).shouldBeEmpty()
        driver.machine.progress shouldBe S3TransferProgress(500, 1_000, IN_PROGRESS)
        copy.progress shouldBe S3TransferProgress(300, 1_000, PAUSED)
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), unavailable, countable = true)).shouldBeEmpty()
        driver.machine.deadline.shouldNotBeNull()
        driver.state shouldBe WAITING
    }

    @Test
    fun `range sizes, rests, headers and checks`() {
        // Given / When / Then: a closed range's size, saturating, and none for a range from an offset or a refused one
        S3ByteRange.Closed(100, 199).size shouldBe 100
        S3ByteRange.Closed(0, Long.MAX_VALUE).size shouldBe Long.MAX_VALUE
        S3ByteRange.Closed(1_000, Long.MAX_VALUE).size shouldBe Long.MAX_VALUE - 999
        S3ByteRange.From(4_000).size.shouldBeNull()
        S3ByteRange.Closed(-1, 10).size.shouldBeNull()
        S3ByteRange.Closed(10, 9).size.shouldBeNull()

        // and its first byte, its rest after kept bytes, and its Range header
        S3ByteRange.From(4_000).firstByte shouldBe 4_000
        S3ByteRange.Closed(100, 199).after(30) shouldBe S3ByteRange.Closed(130, 199)
        S3ByteRange.From(4_000).after(30) shouldBe S3ByteRange.From(4_030)
        S3ByteRange.Closed(100, 199).header() shouldBe "bytes=100-199"
        S3ByteRange.From(4_000).header() shouldBe "bytes=4000-"

        // and the ranges the download refuses, a one-byte range at 0 and an empty object's From(0) being valid
        DownloadErrors.invalidRange(S3ByteRange.Closed(-1, 10))?.message shouldBe
            "bytesRange starts at byte -1; it must start at byte 0 or later."
        DownloadErrors.invalidRange(S3ByteRange.From(-1))?.message shouldBe
            "bytesRange starts at byte -1; it must start at byte 0 or later."
        DownloadErrors.invalidRange(S3ByteRange.Closed(10, 1))?.message shouldBe
            "bytesRange ends at byte 1, before its first byte, 10."
        DownloadErrors.invalidRange(S3ByteRange.Closed(10, 1))?.recoverySuggestion shouldBe
            "Pass offsets that count from 0, both ends included, such as S3ByteRange.Closed(0, 1023) for the first " +
            "KiB, or S3ByteRange.From(1024) for the rest of the object after it."
        DownloadErrors.invalidRange(S3ByteRange.Closed(0, 0)).shouldBeNull()
        DownloadErrors.invalidRange(S3ByteRange.From(0)).shouldBeNull()
    }

    @Test
    fun `a response holds the transfer's bytes only where it starts and ends where they do, if a range was asked`() {
        // Given: an attempt's 2xx, what it asked for, its If-Match, the bytes it kept, whether the transfer asks for a
        // range and the most bytes a resumed range holds, as Swift's DownloadedObjectTests' table of whether a response
        // holds its range, and a whole object's first attempt, whose 2xx Swift's new download without a range takes
        // unchecked
        data class Case(
            val name: String,
            val response: ObjectResponse,
            val asked: S3ByteRange?,
            val from: Long,
            val expected: Placement,
            val ifMatch: String? = null,
            val whole: Boolean = asked == null,
            val limit: Long? = null
        )
        val cases = listOf(
            Case("a whole object's 200", wholeObject(1_000), null, 0, Placement.At(0)),
            Case("an empty object's 200", wholeObject(0), null, 0, Placement.At(0)),
            Case("a whole object's 206", partialObject(0, 999, 1_000), null, 0, Placement.At(0)),
            Case("part of an object, unasked", partialObject(0, 499, 1_000), null, 0, Placement.At(0)),
            Case("a whole object's 206 from another byte", partialObject(100, 599, 1_000), null, 0, Placement.At(0)),
            Case(
                "a closed range's 206",
                partialObject(100, 199, 1_000),
                S3ByteRange.Closed(100, 199),
                0,
                Placement.At(0)
            ),
            Case(
                "a closed range past the end, cut",
                partialObject(100, 999, 1_000),
                S3ByteRange.Closed(100, 5_000),
                0,
                Placement.At(0)
            ),
            Case(
                "a range's other start",
                partialObject(0, 99, 1_000),
                S3ByteRange.Closed(100, 199),
                0,
                Placement.Misplaced
            ),
            Case(
                "a range's other end",
                partialObject(100, 149, 1_000),
                S3ByteRange.Closed(100, 199),
                0,
                Placement.Misplaced
            ),
            Case("an offset's 206", partialObject(4_000, 9_999, 10_000), S3ByteRange.From(4_000), 0, Placement.At(0)),
            Case(
                "an offset's 206 short of the end",
                partialObject(4_000, 8_999, 10_000),
                S3ByteRange.From(4_000),
                0,
                Placement.Misplaced
            ),
            Case(
                "a 206 of unknown size",
                partialObject(100, 149, null),
                S3ByteRange.Closed(100, 199),
                0,
                Placement.At(0)
            ),
            Case(
                "a 206 without Content-Range, first attempt",
                partialObject(0, 9, 10).copy(contentRange = null),
                S3ByteRange.Closed(100, 199),
                0,
                Placement.At(0)
            ),
            Case("a range's 200", wholeObject(9_000), S3ByteRange.Closed(1_000, 1_999), 0, Placement.Misplaced),
            Case(
                "a range to the end's 200",
                wholeObject(9_000),
                S3ByteRange.Closed(0, Long.MAX_VALUE),
                0,
                Placement.At(0)
            ),
            Case(
                "a range short of the end's 200",
                wholeObject(9_000),
                S3ByteRange.Closed(0, 99),
                0,
                Placement.Misplaced
            ),
            Case(
                "a range to the object's last byte's 200",
                wholeObject(9_000),
                S3ByteRange.Closed(0, 8_999),
                0,
                Placement.At(0)
            ),
            Case(
                "a range one byte short of the object's end's 200",
                wholeObject(9_000),
                S3ByteRange.Closed(0, 8_998),
                0,
                Placement.Misplaced
            ),
            Case("From(0)'s 200", wholeObject(9_000), S3ByteRange.From(0), 0, Placement.At(0)),
            Case(
                "a 200 without a length",
                wholeObject(9_000, contentLength = null),
                S3ByteRange.Closed(0, 99),
                0,
                Placement.At(0)
            ),
            Case(
                "a resumed 206",
                partialObject(400, 999, 1_000),
                S3ByteRange.From(400),
                400,
                Placement.At(400),
                ETAG_1,
                whole = true
            ),
            Case(
                "a resumed range's 206",
                partialObject(1_300, 1_999, 9_000),
                S3ByteRange.Closed(1_300, 1_999),
                300,
                Placement.At(300),
                ETAG_1,
                whole = false,
                limit = 1_000
            ),
            Case(
                "a resumed range's 206 without Content-Range, to its last byte",
                partialObject(1_300, 1_999, 9_000).copy(contentRange = null),
                S3ByteRange.Closed(1_300, 1_999),
                300,
                Placement.At(300),
                ETAG_1,
                whole = false,
                limit = 1_000
            ),
            Case(
                "a resumed range's 206 without Content-Range, one byte past it",
                partialObject(1_300, 2_000, 9_000).copy(contentRange = null),
                S3ByteRange.Closed(1_300, 1_999),
                300,
                Placement.Misplaced,
                ETAG_1,
                whole = false,
                limit = 1_000
            ),
            Case(
                "a resumed range's 206 of unknown size, past it",
                partialObject(1_300, 2_299, null),
                S3ByteRange.Closed(1_300, 1_999),
                300,
                Placement.Misplaced,
                ETAG_1,
                whole = false,
                limit = 1_000
            ),
            Case(
                "a resumed 206 from another byte",
                partialObject(350, 999, 1_000),
                S3ByteRange.From(400),
                400,
                Placement.Misplaced,
                ETAG_1,
                whole = true
            ),
            Case(
                "a resumed 206 without Content-Range",
                partialObject(400, 999, 1_000).copy(contentRange = null),
                S3ByteRange.From(400),
                400,
                Placement.At(400),
                ETAG_1,
                whole = true
            ),
            Case(
                "a resumed whole object's 200",
                wholeObject(1_000),
                S3ByteRange.From(400),
                400,
                Placement.At(0),
                ETAG_1,
                true
            ),
            Case(
                "a resumed range's 200",
                wholeObject(9_000),
                S3ByteRange.Closed(1_300, 1_999),
                300,
                Placement.Misplaced,
                ETAG_1,
                whole = false
            ),
            Case(
                "a resumed offset's 200",
                wholeObject(9_000),
                S3ByteRange.From(4_300),
                300,
                Placement.Misplaced,
                ETAG_1,
                whole = false
            ),
            Case(
                "another version's 206",
                partialObject(400, 999, 1_000, eTag = ETAG_2),
                S3ByteRange.From(400),
                400,
                Placement.OtherVersion,
                ETAG_1,
                whole = true
            ),
            Case("another version's 200", wholeObject(1_000, eTag = ETAG_2), null, 0, Placement.OtherVersion, ETAG_1),
            Case("no ETag, when pinned", wholeObject(1_000, eTag = null), null, 0, Placement.OtherVersion, ETAG_1)
        )

        cases.forEach { case ->
            // When
            val placed = placement(case.response, case.asked, case.ifMatch, case.from, case.whole, case.limit)

            // Then
            withClue(case.name) { placed shouldBe case.expected }
        }
    }

    @Test
    fun `the item comes from the response, with the whole object's size from Content-Range else Content-Length`() {
        // Given: a 200 with every field, a ranged 206, a 206 of unknown size, and a 200 with only its status
        val full = wholeObject(
            size = 100,
            versionId = "version-1",
            lastModifiedMs = 1_792_567_680_000,
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100", "color" to "blue")
        )

        // When / Then: as getProperties' HeadObject gives them, the ETag quoted
        full.toItem("public/photo.jpg") shouldBe S3Item(
            path = "public/photo.jpg",
            size = 100,
            lastModified = Instant.parse("2026-10-21T07:28:00Z"),
            eTag = ETAG_1,
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100", "color" to "blue"),
            versionId = "version-1"
        )
        partialObject(100, 199, 5_000).toItem("k").size shouldBe 5_000
        partialObject(100, 199, null).toItem("k").size.shouldBeNull()
        ObjectResponse(200, null, null, null, null, null, null, emptyMap()).toItem("k") shouldBe S3Item("k")
        partialObject(100, 199, 5_000).bodyLength shouldBe 100
        partialObject(100, 199, 5_000).copy(contentLength = null).bodyLength shouldBe 100
        ObjectResponse(206, null, null, null, ContentRange(10, 19, 20), null, null, emptyMap()).bodyLength shouldBe 10
        wholeObject(9, contentLength = null).bodyLength.shouldBeNull()
    }

    @Test
    fun `an attempt's bytes count once its response is taken, and the result is the sink's own array`() {
        // Given: a download whose attempt reports progress before its response, as no transport does
        val driver = Driver()
        driver.running(1)
        driver.step(TransferEvent.Progress(driver.tag(1), 5)).shouldBeEmpty()
        val before = driver.machine.progress

        // When: its response and body come, and the sink has its 10 bytes and is cut to them
        driver.step(TransferEvent.AttemptStarted(driver.tag(1), wholeObject(10)))
        val data = ByteArray(10) { it.toByte() }
        sink.reserve(10)
        sink.write(0, data, 0, 10)
        sink.force()
        driver.step(TransferEvent.AttemptEnded(driver.tag(1), get(wholeObject(10), 10), countable = true))
        val finish = driver.step(TransferEvent.Checkpointed(driver.tag(1), 10)).single()

        // Then: nothing counted before the response; the result is the sink's array, not a copy, and the item the
        // response's
        before shouldBe S3TransferProgress(0, null, IN_PROGRESS)
        val result = finish.shouldBeInstanceOf<TransferAction.Finish>().outcome
            .shouldBeInstanceOf<Result.Success<TransferValue>>().data.shouldBeInstanceOf<TransferValue.Data>().result
        result.data shouldBeSameInstanceAs sink.data
        result.data shouldBe data
        result.item shouldBe S3Item("public/video.mp4", size = 10, eTag = ETAG_1)
        driver.machine.progress shouldBe S3TransferProgress(10, 10, S3TransferState.COMPLETED)
    }
}
