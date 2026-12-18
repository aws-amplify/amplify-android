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
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.machines.firstByte
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.RecordingSink
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesCut
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.submitDownload
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * downloadData's pauses, resumes and restarts on a fake transport and virtual time, as Swift's DownloadDataResumeTests
 * test theirs (§5.13, §5.14): a resume continues from the bytes kept, pinned to the first 2xx's ETag, or with every
 * byte kept asks for none; a changed object, a 416 and a response that isn't the transfer's bytes each restart as the
 * plan says; a closed gate leaves a GetObject running, and a block's cut asks for the rest at the reopening (§5.8); and
 * no two attempts of one download write at once (G10), checked at every GetObject's start.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class DownloadDataResumeTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // Whether each GetObject, as it started, found every earlier one ended (G10), in call order.
    private val alone = CopyOnWriteArrayList<Boolean>()

    // Answers as [answer] does, after recording whether every earlier GetObject had ended.
    private fun FakeTransport.alone(answer: Answer): Answer = {
        alone += calls.takeWhile { it !== this }.all { it.ended }
        answer()
    }

    // Scripts each answer for the next GetObjects, each checking that it runs alone.
    private fun FakeTransport.gets(vararg answers: Answer) = script(GET, *answers.map { alone(it) }.toTypedArray())

    @Test
    fun `a paused download resumes from its bytes, pinned to its first response's ETag`() = engineTest { engine ->
        // Given: a download of a 1,000-byte object, into a sink whose arrays the test sees, whose first attempt holds
        // after 500 bytes
        val object1000 = objectBytes(1_000)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), object1000, before = 500),
            serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
        )
        val recording = RecordingSink()
        val download = engine.submitDownload(sink = recording.sink)
        advanceUntilIdle()

        // When: it is paused, then resumed
        download.operation.pause()
        advanceUntilIdle()
        val paused = download.handle.snapshot
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: paused at 500 of 1,000; the resume asked for bytes=500- with If-Match on the first ETag, alone; the
        // data is the object, in the one array the first response sized, which the resume wrote on in place (D48)
        paused shouldBe S3TransferProgress(500, 1_000, PAUSED)
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(500))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
        result.data shouldBe object1000
        result.item.eTag shouldBe ETAG_1
        recording.arrays.map { it.size } shouldBe listOf(1_000)
        result.data shouldBeSameInstanceAs recording.arrays.single()
        alone shouldBe listOf(true, true)
    }

    @Test
    fun `a paused ranged download resumes inside its range`() = engineTest { engine ->
        // Given: a download of bytes 1,000 to 1,999 of a 9,000-byte object, held after 400 of them; its resume holds
        // after 300 more
        val object9000 = objectBytes(9_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.gets(
            servesHeld(partialObject(1_000, 1_999, 9_000), object9000.copyOfRange(1_000, 2_000), before = 400),
            servesHeld(partialObject(1_400, 1_999, 9_000), object9000.copyOfRange(1_400, 2_000), before = 300, gate)
        )
        val download = engine.submitDownload(S3ByteRange.Closed(1_000, 1_999))
        advanceUntilIdle()

        // When
        download.operation.pause()
        advanceUntilIdle()
        val paused = download.handle.snapshot
        download.operation.resume()
        advanceUntilIdle()
        val resumed = download.handle.snapshot
        gate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: paused at 400 of 1,000, then 700 while the resume's body arrives, its bytes counted from where they go;
        // the resume asked for bytes=1400-1999, inside the range, pinned; the data is the range, and the item has the
        // object's size
        paused shouldBe S3TransferProgress(400, 1_000, PAUSED)
        resumed shouldBe S3TransferProgress(700, 1_000, IN_PROGRESS)
        engine.transport.gets.map { it.range } shouldBe
            listOf(S3ByteRange.Closed(1_000, 1_999), S3ByteRange.Closed(1_400, 1_999))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
        result.data shouldBe object9000.copyOfRange(1_000, 2_000)
        result.item.size shouldBe 9_000
        download.handle.snapshot shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `a pause before a response pins nothing, and the resume asks for the range again`() = engineTest { engine ->
        // Given: a download whose first attempt waits before its response
        val object1000 = objectBytes(1_000)
        engine.transport.gets(
            { CompletableDeferred<Unit>().await() },
            serves(wholeObject(1_000), object1000)
        )
        val download = engine.submitDownload()
        advanceUntilIdle()

        // When
        download.operation.pause()
        advanceUntilIdle()
        download.operation.resume()
        download.operation.result().shouldBeSuccess().data.data shouldBe object1000

        // Then: both attempts asked for the whole object without If-Match: no version had been pinned
        engine.transport.gets.map { it.range } shouldBe listOf(null, null)
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, null)
    }

    @Test
    fun `a second pause keeps the version the first response pinned`() = engineTest { engine ->
        // Given: a download paused at 300 bytes, resumed, and holding again at 500
        val object1000 = objectBytes(1_000)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), object1000, before = 300),
            servesHeld(partialObject(300, 999, 1_000), object1000.copyOfRange(300, 1_000), before = 200),
            serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()
        download.operation.resume()
        advanceUntilIdle()

        // When: it is paused and resumed again
        download.operation.pause()
        advanceUntilIdle()
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: each resume asked for the rest with If-Match on the first response's ETag, and the data is the object
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(300), S3ByteRange.From(500))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1)
        result.data shouldBe object1000
        alone shouldBe listOf(true, true, true)
    }

    @Test
    fun `a changed object restarts the download once, then fails it`() = engineTest { engine ->
        // Given: a download paused at 600 of 1,000 bytes of "etag-1", whose object is then replaced twice
        val v1 = objectBytes(1_000, seed = 1)
        val v2 = objectBytes(1_000, seed = 2)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), v1, before = 600),
            throwing(s3Failure(412, "PreconditionFailed")),
            servesHeld(wholeObject(1_000, eTag = ETAG_2), v2, before = 300),
            throwing(s3Failure(412, "PreconditionFailed"))
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When: it is resumed, which gets a 412, and the download that follows is paused and resumed again, which
        // gets a 412 too
        download.operation.resume()
        advanceUntilIdle()
        val afterRestart = download.handle.snapshot
        download.operation.pause()
        advanceUntilIdle()
        download.operation.resume()
        advanceUntilIdle()

        // Then: the first 412 restarted it from its first byte without If-Match, uncounted, the next pinned to the new
        // ETag; the second failed it with the mapper's 412 text, a service error
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(600), null, S3ByteRange.From(300))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, null, ETAG_2)
        afterRestart shouldBe S3TransferProgress(600, 1_000, IN_PROGRESS)
        val error = download.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ServiceException>()
        error.message shouldBe
            "The object changed while it was being downloaded. S3 returned HTTP 412 PreconditionFailed."
        error.recoverySuggestion shouldBe "Start the download again."
        error.statusCode shouldBe 412
        error.s3ErrorCode shouldBe "PreconditionFailed"
    }

    @Test
    fun `a resumed response of another ETag is the object changing`() = engineTest { engine ->
        // Given: a download paused at 400 bytes of "etag-1", whose resume an endpoint that ignores If-Match answers
        // with bytes of "etag-2", and the same after the restart
        val v1 = objectBytes(1_000, seed = 1)
        val v2 = objectBytes(1_000, seed = 2)
        val v3 = objectBytes(1_000, seed = 3)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), v1, before = 400),
            servesHeld(partialObject(400, 999, 1_000, eTag = ETAG_2), v2.copyOfRange(400, 1_000), 100, stray = 100),
            servesHeld(wholeObject(1_000, eTag = ETAG_2), v2, before = 200),
            serves(partialObject(200, 999, 1_000, eTag = "\"etag-3\""), v3.copyOfRange(200, 1_000))
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When: it is resumed, gets the other version, starts again, and is paused and resumed once more
        download.operation.resume()
        advanceUntilIdle()
        val restarted = engine.transport.gets.size
        download.operation.pause()
        advanceUntilIdle()
        download.operation.resume()
        advanceUntilIdle()

        // Then: the other version's 206 was stopped and the object asked for again from its first byte, once, without
        // If-Match, alone; the next one of another ETag failed it
        restarted shouldBe 3
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(400), null, S3ByteRange.From(200))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, null, ETAG_2)
        val error = download.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ServiceException>()
        error.message shouldBe "The object changed while it was being downloaded. S3 returned HTTP 206 with another " +
            "ETag."
        error.statusCode shouldBe 206
        alone shouldBe listOf(true, true, true, true)
    }

    @Test
    fun `a resume past the end of a smaller version starts over for it`() = engineTest { engine ->
        // Given: a download paused at 600 of 1,000 bytes, whose object is replaced by a 200-byte version; an endpoint
        // that checks the range before If-Match, as S3, which answers 412 at once, doesn't, answers the resumed offset
        // with 416, then the range's If-Match download with 412
        val v1 = objectBytes(1_000, seed = 1)
        val v2 = objectBytes(200, seed = 2)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), v1, before = 600),
            throwing(s3Failure(416, "InvalidRange")),
            throwing(s3Failure(412, "PreconditionFailed")),
            serves(wholeObject(200, eTag = ETAG_2), v2)
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: the 416 restarted it still pinned, the 412 without the pin, each uncounted, and the data is the new
        // version's 200 bytes
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(600), null, null)
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1, null)
        result.data shouldBe v2
        download.handle.snapshot shouldBe S3TransferProgress(600, 600, COMPLETED)
    }

    @Test
    fun `a resumed range answered with the whole object is stopped and asked for again`() = engineTest { engine ->
        // Given: downloads of bytes 1,000 to 1,999, and from byte 4,000, of a 9,000-byte object, into sinks whose
        // arrays the test sees, each paused at 300; an endpoint answers each resume with the whole object, whose body
        // holds after 1,000 bytes and on its stop writes 1,000 more; the range asked again holds before its body
        val object9000 = objectBytes(9_000)
        val ranges = listOf(S3ByteRange.Closed(1_000, 1_999), S3ByteRange.From(4_000))
        ranges.forEach { range ->
            val first = range.firstByte
            val last = if (range is S3ByteRange.Closed) range.last else 8_999L
            val wanted = object9000.copyOfRange(first.toInt(), last.toInt() + 1)
            val again = CompletableDeferred<Unit>()
            engine.transport.gets(
                servesHeld(partialObject(first, last, 9_000), wanted, before = 300),
                servesHeld(wholeObject(9_000), object9000, before = 1_000, stray = 1_000),
                servesHeld(partialObject(first, last, 9_000), wanted, before = 0, again)
            )
            val recording = RecordingSink()
            val download = engine.submitDownload(range, sink = recording.sink)
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()

            // When
            download.operation.resume()
            advanceUntilIdle()
            val beforeItsBody = recording.arrays.map { it.copyOf() }
            again.complete(Unit)
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the whole object was stopped at its response and never written: the range's one array still held
            // its 300 bytes and nothing after them when the range was asked for again from its first byte, still
            // pinned, alone; the data is the range, in that array
            withClue(range) {
                beforeItsBody.map { it.size } shouldBe listOf(wanted.size)
                beforeItsBody.single().copyOf(300) shouldBe wanted.copyOf(300)
                beforeItsBody.single().copyOfRange(300, wanted.size) shouldBe ByteArray(wanted.size - 300)
                result.data shouldBe wanted
                result.data shouldBeSameInstanceAs recording.arrays.single()
            }
        }
        engine.transport.gets.map { it.range } shouldBe listOf(
            S3ByteRange.Closed(1_000, 1_999),
            S3ByteRange.Closed(1_300, 1_999),
            S3ByteRange.Closed(1_000, 1_999),
            S3ByteRange.From(4_000),
            S3ByteRange.From(4_300),
            S3ByteRange.From(4_000)
        )
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1, null, ETAG_1, ETAG_1)
        engine.transport.calls.filter { it.operation == GET }.map { it.cancelled } shouldBe
            listOf(true, true, false, true, true, false)
        alone shouldBe List(6) { true }
    }

    @Test
    fun `a resumed range's 206 that would run past the range is never written, and the range is asked again`() =
        engineTest { engine ->
            // Given: a download of bytes 0 to 999 of a 1,000-byte object, into a sink whose arrays the test sees, paused
            // at 400; an endpoint answers its resume with a 206 that has no Content-Range and a Content-Length of
            // 5,000, whose body holds after 1,000 bytes and on its stop writes 1,000 more; the range asked again holds
            // before its body
            val object1000 = objectBytes(1_000)
            val range = S3ByteRange.Closed(0, 999)
            val again = CompletableDeferred<Unit>()
            val runsOn = partialObject(400, 999, 1_000).copy(contentRange = null, contentLength = 5_000)
            engine.transport.gets(
                servesHeld(partialObject(0, 999, 1_000), object1000, before = 400),
                servesHeld(runsOn, objectBytes(5_000, seed = 9), before = 1_000, stray = 1_000),
                servesHeld(partialObject(0, 999, 1_000), object1000, before = 0, again)
            )
            val recording = RecordingSink()
            val download = engine.submitDownload(range, sink = recording.sink)
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()

            // When
            download.operation.resume()
            advanceUntilIdle()
            val beforeItsBody = recording.arrays.map { it.copyOf() }
            again.complete(Unit)
            val result = download.operation.result().shouldBeSuccess().data

            // Then: as Swift cancels a resumed task that reports more than its resumedRangeLimit, the 206 was stopped at
            // its response and never written: the range's one array still held the 400 bytes kept and nothing after
            // them, and no array of its 5,400 bytes was made, when the range was asked for again from its first byte,
            // still pinned, alone; the data is the range, in that array
            engine.transport.gets.map { it.range } shouldBe listOf(range, S3ByteRange.Closed(400, 999), range)
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1)
            beforeItsBody.map { it.size } shouldBe listOf(1_000)
            beforeItsBody.single().copyOf(400) shouldBe object1000.copyOf(400)
            beforeItsBody.single().copyOfRange(400, 1_000) shouldBe ByteArray(600)
            result.data shouldBe object1000
            result.data shouldBeSameInstanceAs recording.arrays.single()
            alone shouldBe listOf(true, true, true)
        }

    @Test
    fun `a resumed whole download answered with the whole object keeps its body`() = engineTest { engine ->
        // Given: a download of a whole object paused at 400 bytes, whose resume an endpoint answers with a 200 of the
        // whole object, of the pinned ETag, held after 200 bytes
        val object1000 = objectBytes(1_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.gets(
            servesHeld(wholeObject(1_000), object1000, before = 400),
            servesHeld(wholeObject(1_000), object1000, before = 200, gate)
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When
        download.operation.resume()
        advanceUntilIdle()
        val whileRewriting = download.handle.snapshot
        gate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: its body went from the object's first byte, rewriting the kept bytes, with no other request; progress
        // stayed at 400 until the body passed it (T9), and the data is the object
        engine.transport.gets.size shouldBe 2
        whileRewriting shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
        result.data shouldBe object1000
    }

    @Test
    fun `a resumed range joined from the wrong offset is downloaded again`() = engineTest { engine ->
        // Given: a download paused at 400 bytes, into a sink whose array the test sees, whose resume an endpoint answers
        // from byte 350; the object asked again holds before its body
        val object1000 = objectBytes(1_000)
        val again = CompletableDeferred<Unit>()
        engine.transport.gets(
            servesHeld(wholeObject(1_000), object1000, before = 400),
            servesHeld(partialObject(350, 999, 1_000), object1000.copyOfRange(350, 1_000), before = 100, stray = 100),
            servesHeld(wholeObject(1_000), object1000, before = 0, again)
        )
        val recording = RecordingSink()
        val download = engine.submitDownload(sink = recording.sink)
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When
        download.operation.resume()
        advanceUntilIdle()
        val beforeItsBody = recording.arrays.single().copyOf()
        again.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: the misplaced body was stopped and never written, the array holding the 400 bytes kept and nothing
        // after them when the object was asked for again from its first byte, pinned
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(400), null)
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1)
        beforeItsBody.copyOf(400) shouldBe object1000.copyOf(400)
        beforeItsBody.copyOfRange(400, 1_000) shouldBe ByteArray(600)
        result.data shouldBe object1000
        alone shouldBe listOf(true, true, true)
    }

    @Test
    fun `a resumed 206 without Content-Range is written where it was asked`() = engineTest { engine ->
        // Given: a download of a 1,000-byte object, into a sink whose arrays the test sees, paused at 400 bytes, whose
        // resume an endpoint answers with a 206 that has no Content-Range
        val object1000 = objectBytes(1_000)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), object1000, before = 400),
            serves(partialObject(400, 999, 1_000).copy(contentRange = null), object1000.copyOfRange(400, 1_000))
        )
        val recording = RecordingSink()
        val download = engine.submitDownload(sink = recording.sink)
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: as Swift's holdsBytes takes a response that says too little to check, its body went on after the 400
        // bytes kept, in the one array, with no other request, and the data is the object
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(400))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
        result.data shouldBe object1000
        recording.arrays.map { it.size } shouldBe listOf(1_000)
        alone shouldBe listOf(true, true)
    }

    @Test
    fun `a transient failure keeps the bytes, and its retry asks for the rest`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a download whose first attempt's read times out after 700 of 1,000 bytes
            val object1000 = objectBytes(1_000)
            engine.transport.gets(
                servesCut(wholeObject(1_000), object1000, before = 700, socketTimeout()),
                serves(partialObject(700, 999, 1_000), object1000.copyOfRange(700, 1_000))
            )

            // When
            val download = engine.submitDownload()
            runCurrent()
            advanceTimeBy(250.milliseconds)
            runCurrent()
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the retry asked for bytes=700- with If-Match, and the data is the object
            engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(700))
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
            result.data shouldBe object1000
        }

    @Test
    fun `a network lost under a running download leaves its GetObject running, and its 2xx completes it`() =
        engineTest { engine ->
            // Given: a download of a 1,000-byte object whose GetObject holds after 500 bytes
            val object1000 = objectBytes(1_000)
            val rest = CompletableDeferred<Unit>()
            engine.transport.gets(servesHeld(wholeObject(1_000), object1000, before = 500, gate = rest))
            val download = engine.submitDownload()
            runCurrent()

            // When: the default network is lost, which closes the run gate under the GetObject, for a minute; then the
            // rest of the body arrives
            engine.coordinator.network(NetworkState(available = false, validated = false, blocked = false, epoch = 1))
            advanceTimeBy(60.seconds)
            runCurrent()
            val meanwhile = download.handle.snapshot
            rest.complete(Unit)
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the GetObject ran on, as a lost network cancels nothing in flight; only a block lasting 2 s cuts
            // one (§5.8 rule 2, gate 0c). The download showed its bytes in progress meanwhile, and its 2xx completed
            // it, with no other request
            meanwhile shouldBe S3TransferProgress(500, 1_000, IN_PROGRESS)
            engine.transport.calls.single().cancelled shouldBe false
            result.data shouldBe object1000
        }

    @Test
    fun `a block that lasts 2 s cuts a download short, uncounted, and it asks for the rest once the block ends`() =
        engineTest { engine ->
            // Given: a download of a 1,000-byte object whose first GetObject holds after 500 bytes
            val object1000 = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000), object1000, before = 500),
                serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
            )
            val download = engine.submitDownload()
            runCurrent()

            // When: the network is blocked, as Data Saver blocks it in the background, and stays so for 2 s
            engine.coordinator.network(NetworkState(available = true, validated = true, blocked = true, epoch = 1))
            runCurrent()
            advanceTimeBy(1_999.milliseconds)
            runCurrent()
            val beforeCut = download.handle.snapshot
            val cancelledBeforeCut = engine.transport.calls.single().cancelled
            advanceTimeBy(1.milliseconds)
            runCurrent()

            // Then: the cut stopped the GetObject at 2 s, not before, and the download waits behind the closed gate with
            // the 500 bytes it had, sending nothing more for a minute; the cut is no failure with no response, so none
            // is logged
            beforeCut shouldBe S3TransferProgress(500, 1_000, IN_PROGRESS)
            cancelledBeforeCut shouldBe false
            engine.transport.calls.single().cancelled shouldBe true
            download.handle.snapshot shouldBe S3TransferProgress(500, 1_000, WAITING)
            advanceTimeBy(60.seconds)
            runCurrent()
            engine.transport.gets.size shouldBe 1
            engine.logger.messages.count { (_, message) -> "got no response" in message } shouldBe 0

            // When: the block ends
            engine.coordinator.network(NetworkState(available = true, validated = true, blocked = false, epoch = 1))
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the next attempt asked for bytes=500- with If-Match on the pin, alone, and the data is the object
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe
                listOf(null to null, S3ByteRange.From(500) to ETAG_1)
            result.data shouldBe object1000
            alone shouldBe listOf(true, true)
        }

    @Test
    fun `a pause after the body arrived is a no-op, its 2xx taken`() = engineTest { engine ->
        // Given: a download whose GetObject, once stopped, still returns its 2xx, as one stopped while the SDK closes
        // its response does (T7)
        val object1000 = objectBytes(1_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.gets({
            val serving = servesHeld(wholeObject(1_000), object1000, before = 1_000, gate)
            // As the SDK transport's withSink does: the call's 2xx, though its coroutine was cancelled meanwhile.
            var served: Any? = null
            try {
                withContext(NonCancellable) { served = serving() }
            } catch (e: CancellationException) {
                served ?: throw e
            }
            served
        })
        val download = engine.submitDownload()
        advanceUntilIdle()

        // When: it is paused, and the stopped call then returns
        download.operation.pause()
        advanceUntilIdle()
        val whileStopping = download.handle.state
        gate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: paused while it stopped, then completed with the data, one GetObject in all
        whileStopping shouldBe PAUSED
        result.data shouldBe object1000
        download.handle.state shouldBe COMPLETED
        engine.transport.gets.size shouldBe 1
    }

    @Test
    fun `an OutOfMemoryError as a paused attempt stops keeps its bytes for the resume`() = engineTest { engine ->
        // Given: a download of a 1,000-byte object, into a sink whose arrays the test sees, whose first attempt holds
        // after 500 bytes and, once stopped, runs out of memory, as a buffer its close allocates might; then the rest
        val object1000 = objectBytes(1_000)
        val held = servesHeld(wholeObject(1_000), object1000, before = 500)
        engine.transport.gets(
            {
                try {
                    held()
                } catch (e: CancellationException) {
                    throw OutOfMemoryError("Failed to allocate a 8208 byte allocation with 0 free bytes")
                }
            },
            serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
        )
        val recording = RecordingSink()
        val download = engine.submitDownload(sink = recording.sink)
        advanceUntilIdle()

        // When: it is paused, so its attempt stops and fails so, then resumed
        download.operation.pause()
        advanceUntilIdle()
        val paused = download.handle.snapshot
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: paused at 500 of 1,000, the stopped attempt's failure, whatever its class, ending nothing, and the
        // sink kept its bytes: the resume asked for the rest with If-Match, alone, and wrote it on in the one array
        paused shouldBe S3TransferProgress(500, 1_000, PAUSED)
        engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(500))
        engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
        result.data shouldBe object1000
        recording.arrays.map { it.size } shouldBe listOf(1_000)
        alone shouldBe listOf(true, true)
    }

    @Test
    fun `a resume while the stopped attempt reports starts the next one only after its report`() =
        engineTest { engine ->
            // Given: a download whose GetObject, once stopped, writes one more chunk before it ends (G10)
            val object1000 = objectBytes(1_000)
            val release = CompletableDeferred<Unit>()
            engine.transport.gets(
                {
                    val serving = servesHeld(wholeObject(1_000), object1000, before = 500, stray = 200)
                    try {
                        serving()
                    } finally {
                        withContext(NonCancellable) { release.await() }
                    }
                },
                serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
            )
            val download = engine.submitDownload()
            advanceUntilIdle()

            // When: it is paused and at once resumed, while the stopped call is still ending
            download.operation.pause()
            download.operation.resume()
            advanceUntilIdle()
            val whileEnding = engine.transport.gets.size to download.handle.state
            release.complete(Unit)
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the next attempt started only once the stopped call had ended, from the 500 bytes counted; the
            // data is the object
            whileEnding shouldBe (1 to WAITING)
            engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(500))
            result.data shouldBe object1000
            alone shouldBe listOf(true, true)
        }

    @Test
    fun `G10 for a pause and for the 412, 416 and 200 restarts, then a quick resume, and the bytes match`() =
        engineTest { engine ->
            // Given: a download of bytes 0 to 9,999 of a 10,000-byte object, replaced once, whose 412 is S3's for the
            // replaced object; the 416, which S3 sends a resumed range only past its end, is scripted to drive that
            // restart. Each attempt that a pause stops writes one more chunk as it ends; each restart's body, the 200's
            // included, is stopped the same way
            val v1 = objectBytes(10_000, seed = 1)
            val v2 = objectBytes(10_000, seed = 2)
            val range = S3ByteRange.Closed(0, 9_999)
            engine.transport.gets(
                servesHeld(partialObject(0, 9_999, 10_000), v1, before = 3_000, stray = 1_000),
                throwing(s3Failure(412, "PreconditionFailed")),
                servesHeld(partialObject(0, 9_999, 10_000, eTag = ETAG_2), v2, before = 2_000, stray = 500),
                throwing(s3Failure(416, "InvalidRange")),
                servesHeld(partialObject(0, 9_999, 10_000, eTag = ETAG_2), v2, before = 4_000, stray = 1_000),
                servesHeld(wholeObject(10_000, eTag = ETAG_2), v2, before = 3_000, stray = 3_000),
                serves(partialObject(0, 9_999, 10_000, eTag = ETAG_2), v2)
            )
            val download = engine.submitDownload(range)

            // When: it is paused and resumed after each attempt that holds: the first, the 412's restart, and the
            // 416's, whose resume a 200 of the whole object answers
            repeat(3) {
                advanceUntilIdle()
                download.operation.pause()
                download.operation.resume()
            }
            val result = download.operation.result().shouldBeSuccess().data

            // Then: every GetObject started alone; the 412 restart dropped the pin, the 416 and the 200 restarts kept
            // it; and the data is the new version, each byte where it belongs
            alone shouldBe List(7) { true }
            engine.transport.gets.map { it.range } shouldBe listOf(
                range,
                S3ByteRange.Closed(3_000, 9_999),
                range,
                S3ByteRange.Closed(2_000, 9_999),
                range,
                S3ByteRange.Closed(4_000, 9_999),
                range
            )
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, null, ETAG_2, ETAG_2, ETAG_2, ETAG_2)
            result.data shouldBe v2
            download.handle.snapshot shouldBe S3TransferProgress(10_000, 10_000, COMPLETED)
        }

    @Test
    fun `a cancel while pausing cancels, and the stopped attempt's report changes nothing`() = engineTest { engine ->
        // Given: a download whose stopped GetObject ends only when the test lets it
        val release = CompletableDeferred<Unit>()
        engine.transport.gets({
            val serving = servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100)
            try {
                serving()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        })
        val download = engine.submitDownload()
        advanceUntilIdle()

        // When: it is paused, then cancelled before the stopped call ends, which then ends
        download.operation.pause()
        download.operation.cancel()
        advanceUntilIdle()
        val beforeTheReport = download.handle.state
        release.complete(Unit)
        advanceUntilIdle()

        // Then: cancelled at once, at 100 bytes, and no other request followed
        beforeTheReport shouldBe CANCELLED
        download.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        download.handle.snapshot shouldBe S3TransferProgress(100, 1_000, CANCELLED)
        engine.transport.gets.size shouldBe 1
    }

    @Test
    fun `a download paused while its path resolves waits for its resume`() = engineTest { engine ->
        // Given: a download of an identity path whose identity ID provider waits
        val answer = CompletableDeferred<String>()
        val context = testContext(IdentityIdProvider { answer.await() })
        engine.transport.gets(serves(wholeObject(10), objectBytes(10)))
        val download = engine.submitDownload(
            path = S3Path.fromIdentityId {
                "private/$it/photo.jpg"
            },
            context = context
        )
        advanceUntilIdle()

        // When: it is paused, the provider answers, and only later is it resumed
        download.operation.pause()
        advanceUntilIdle()
        answer.complete("us-east-1:abcd")
        advanceUntilIdle()
        val beforeResume = engine.transport.gets.size to download.handle.state
        download.operation.resume()
        download.operation.result().shouldBeSuccess()

        // Then: nothing was sent until the resume, which sent the key the provider's ID built
        beforeResume shouldBe (0 to PAUSED)
        engine.transport.gets.single().target.key shouldBe "private/us-east-1:abcd/photo.jpg"
    }

    @Test
    fun `a pause while a retry waits holds it until the resume, whose budget starts again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a download whose first attempt gets a 503, so it waits 0.25 s to retry
            engine.transport.gets(
                throwing(s3Failure(503)),
                throwing(s3Failure(503)),
                serves(wholeObject(10), objectBytes(10))
            )
            val download = engine.submitDownload()
            runCurrent()

            // When: it is paused while it waits, time passes, and it is resumed
            download.operation.pause()
            advanceTimeBy(10.seconds)
            runCurrent()
            val whilePaused = engine.transport.gets.size to download.handle.state
            download.operation.resume()
            runCurrent()
            val atTheResume = engine.transport.gets.size
            advanceTimeBy(249.milliseconds)
            runCurrent()
            val beforeTheBackoff = engine.transport.gets.size
            advanceTimeBy(1.milliseconds)
            runCurrent()
            val atTheBackoff = engine.transport.gets.size

            // Then: no attempt while paused; the resume sent one at once, and its 503 waited the first backoff, 0.25 s,
            // again, not the second's 0.5 s: a new budget
            whilePaused shouldBe (1 to PAUSED)
            atTheResume shouldBe 2
            beforeTheBackoff shouldBe 2
            atTheBackoff shouldBe 3
            download.operation.result().shouldBeSuccess()
            engine.transport.gets.size shouldBe 3
        }

    @Test
    fun `a resume while a stopped attempt reports starts a new budget too`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a download whose first attempt gets a 503, so it retries after 0.25 s, and whose retry holds
            // before its response, its stopped call ending only when the test lets it
            val release = CompletableDeferred<Unit>()
            engine.transport.gets(
                throwing(s3Failure(503)),
                {
                    try {
                        CompletableDeferred<Unit>().await()
                    } finally {
                        withContext(NonCancellable) { release.await() }
                    }
                },
                throwing(s3Failure(503)),
                serves(wholeObject(10), objectBytes(10))
            )
            val download = engine.submitDownload()
            runCurrent()
            advanceTimeBy(250.milliseconds)
            runCurrent()

            // When: the retry is paused and at once resumed, then its call ends, and the next attempt gets a 503 too
            download.operation.pause()
            download.operation.resume()
            runCurrent()
            val whileStopping = engine.transport.gets.size
            release.complete(Unit)
            runCurrent()
            val afterTheReport = engine.transport.gets.size
            advanceTimeBy(249.milliseconds)
            runCurrent()
            val beforeTheBackoff = engine.transport.gets.size
            advanceTimeBy(1.milliseconds)
            runCurrent()
            val atTheBackoff = engine.transport.gets.size

            // Then: the next attempt started once the stopped call reported, and its 503 waited the first backoff,
            // 0.25 s, not the second's 0.5 s: the resume during the stop started a new budget
            whileStopping shouldBe 2
            afterTheReport shouldBe 3
            beforeTheBackoff shouldBe 3
            atTheBackoff shouldBe 4
            download.operation.result().shouldBeSuccess()
        }

    @Test
    fun `a download paused while it waits for a slot gives the want up until its resume`() = engineTest { engine ->
        // Given: five downloads, the first four of which hold the scope's four data-request slots
        val gates = List(4) { CompletableDeferred<Unit>() }
        gates.forEach { gate -> engine.transport.gets(servesHeld(wholeObject(100), objectBytes(100), 10, gate)) }
        engine.transport.gets(serves(wholeObject(100), objectBytes(100)))
        val downloads = List(5) { engine.submitDownload() }
        advanceUntilIdle()
        val waiting = downloads.last()
        val beforeThePause = waiting.handle.state

        // When: the fifth is paused while it waits, the first finishes, freeing a slot, and only later is the fifth
        // resumed
        waiting.operation.pause()
        advanceUntilIdle()
        gates.first().complete(Unit)
        advanceUntilIdle()
        val whilePaused = engine.transport.gets.size to waiting.handle.state
        waiting.operation.resume()
        val result = waiting.operation.result()

        // Then: it waited, was paused with no GetObject, the freed slot started nothing for it, and the resume did
        downloads.first().handle.state shouldBe COMPLETED
        beforeThePause shouldBe WAITING
        whilePaused shouldBe (4 to PAUSED)
        result.shouldBeSuccess()
        engine.transport.gets.size shouldBe 5
        gates.drop(1).forEach { it.complete(Unit) }
        downloads.dropLast(1).forEach { it.operation.result().shouldBeSuccess() }
    }

    @Test
    fun `a download paused after its last byte, before its call returned, finishes at its resume with no request`() =
        engineTest { engine ->
            // Given: downloads of a whole 1,000-byte object and of bytes 0 to 999 of a 50,000-byte one, each held after
            // its body's last byte, as when a pause lands between the copy loop's last write and the call's return
            val object50000 = objectBytes(50_000)
            val whole = object50000.copyOf(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000), whole, before = 1_000),
                servesHeld(partialObject(0, 999, 50_000), whole, before = 1_000)
            )
            val downloads = listOf(engine.submitDownload(), engine.submitDownload(S3ByteRange.Closed(0, 999)))
            advanceUntilIdle()

            // When: each is paused, which stops its call, and then resumed
            downloads.forEach { it.operation.pause() }
            advanceUntilIdle()
            val paused = downloads.map { it.handle.snapshot }
            downloads.forEach { it.operation.resume() }
            val results = downloads.map { it.operation.result().shouldBeSuccess().data }

            // Then: each was paused holding all 1,000 bytes, and its resume sent nothing, which could only have asked
            // past their end (bytes=1000-, or bytes=1000-999 for the range): the data is its bytes
            paused shouldBe List(2) { S3TransferProgress(1_000, 1_000, PAUSED) }
            engine.transport.gets.size shouldBe 2
            results.forEach { it.data shouldBe whole }
            downloads.map { it.handle.snapshot } shouldBe List(2) { S3TransferProgress(1_000, 1_000, COMPLETED) }
        }

    @Test
    fun `a whole download paused after the last byte of a part asks for the rest at its resume`() =
        engineTest { engine ->
            // Given: a download of a whole 1,000-byte object whose first GetObject an endpoint answers with a 206 of
            // bytes 0 to 499, which a whole object's first attempt takes, as Swift's does, held after its last byte, as
            // when a pause lands between the copy loop's last write and the call's return; the resume gets the rest
            val object1000 = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(partialObject(0, 499, 1_000), object1000.copyOf(500), before = 500),
                serves(partialObject(500, 999, 1_000), object1000.copyOfRange(500, 1_000))
            )
            val download = engine.submitDownload()
            advanceUntilIdle()

            // When: it is paused, which stops its call, and then resumed
            download.operation.pause()
            advanceUntilIdle()
            val paused = download.handle.snapshot
            download.operation.resume()
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the part doesn't hold the object, as Swift's pausedTaskFinished reads it, so its 500 bytes aren't
            // every byte: the resume asked for bytes=500- with If-Match on its ETag, as Swift's resume data does,
            // rather than finishing with the part, alone; the data is the object
            paused shouldBe S3TransferProgress(500, 500, PAUSED)
            engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(500))
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
            result.data shouldBe object1000
            download.handle.snapshot shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
            alone shouldBe listOf(true, true)
        }

    @Test
    fun `a resume past every byte of an object whose size no response gave asks past its end, and starts again`() =
        engineTest { engine ->
            // Given: a download whose 200 gave no Content-Length, held after its body's last byte, whose resume S3
            // answers with 416, the one resumed 416 it sends under If-Match
            val object1000 = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000, contentLength = null), object1000, before = 1_000),
                throwing(s3Failure(416, "InvalidRange")),
                serves(wholeObject(1_000), object1000)
            )
            val download = engine.submitDownload()
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()

            // When
            download.operation.resume()
            val result = download.operation.result().shouldBeSuccess().data

            // Then: the resume asked for bytes=1000-, pinned; its 416 started the object again from its first byte,
            // still pinned, uncounted; the data is the object
            engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(1_000), null)
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1, ETAG_1)
            result.data shouldBe object1000
        }

    @Test
    fun `a cancelled or released paused download is forgotten, with nothing more sent`() = engineTest { engine ->
        // Given: two downloads paused after their first bytes
        repeat(2) { engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100)) }
        val cancelled = engine.submitDownload()
        val released = engine.submitDownload()
        advanceUntilIdle()
        cancelled.operation.pause()
        released.operation.pause()
        advanceUntilIdle()

        // When: one is cancelled and the other's operation is released, as a collection would
        cancelled.operation.cancel()
        engine.release(released.id)
        engine.coordinator.quiesce()
        advanceUntilIdle()

        // Then: both are cancelled, the coordinator holds neither, and nothing more was sent
        cancelled.handle.state shouldBe CANCELLED
        released.handle.state shouldBe CANCELLED
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
        engine.transport.gets.size shouldBe 2
        engine.transport.calls.all { it.cancelled }.shouldBeTrue()
    }

    @Test
    fun `a running download whose operation is released is cancelled, its GetObject too`() = engineTest { engine ->
        // Given: a running download, and the store it never uses
        engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100))
        val download = engine.submitDownload()
        advanceUntilIdle()

        // When: its operation is released, as a collection would, and the coordinator applies its next input
        engine.release(download.id)
        engine.coordinator.quiesce()
        advanceUntilIdle()

        // Then: cancelled with the cancel's error, which nothing can read but the test's handle, and its call too; the
        // coordinator forgot it, and the store saw nothing
        download.handle.state shouldBe CANCELLED
        engine.transport.calls.single().cancelled.shouldBeTrue()
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
        engine.store.log.shouldBeEmpty()
    }
}
