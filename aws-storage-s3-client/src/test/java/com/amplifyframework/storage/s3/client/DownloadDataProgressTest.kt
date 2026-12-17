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
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.RecordingSink
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesCut
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.submitDownload
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * downloadData's transfer on a fake transport and virtual time, as Swift's DownloadDataTests test theirs: its progress
 * and totals, how its errors map and are retried, cancellation, its slots, and the ways an object too large for memory
 * fails: the array's cap, the sink's ceiling, and an OutOfMemoryError at the allocation or after it. Its pauses,
 * resumes and restarts are DownloadDataResumeTest's.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class DownloadDataProgressTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // Runs until the coordinator is quiet, then gives the transfer's snapshot.
    private suspend fun TestScope.settled(coordinator: TransferCoordinator, snapshot: () -> S3TransferProgress) = run {
        advanceUntilIdle()
        coordinator.quiesce()
        snapshot()
    }

    @Test
    fun `a ranged download's total is the range's size`() = engineTest { engine ->
        // Given: a download of bytes 1,000 to 1,999 of a 9,000-byte object, whose response holds after 400 bytes
        val object9000 = objectBytes(9_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(
            GET,
            servesHeld(partialObject(1_000, 1_999, 9_000), object9000.copyOfRange(1_000, 2_000), before = 400, gate)
        )

        // When
        val download = engine.submitDownload(S3ByteRange.Closed(1_000, 1_999))
        val initial = download.handle.snapshot
        val held = settled(engine.coordinator) { download.handle.snapshot }
        gate.complete(Unit)
        val result = download.operation.result()

        // Then: 0 of 1,000 waiting before its attempt, 400 of 1,000 in progress, and 1,000 of 1,000 completed, the data
        // the range's bytes
        initial shouldBe S3TransferProgress(0, 1_000, WAITING)
        held shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
        download.handle.snapshot shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
        result.shouldBeSuccess().data.data shouldBe object9000.copyOfRange(1_000, 2_000)
    }

    @Test
    fun `a closed range past the object's end counts out of the bytes S3 sends`() = engineTest { engine ->
        // Given: downloads of bytes 0 to 1,048,575 of a 204,800-byte object, and of bytes from 1,000 to the largest
        // offset of a 100,000-byte one, each held after its first 1,000 bytes
        val ranges = listOf(
            Triple(S3ByteRange.Closed(0, 1_048_575), 1_048_576L, partialObject(0, 204_799, 204_800)),
            Triple(
                S3ByteRange.Closed(1_000, Long.MAX_VALUE),
                Long.MAX_VALUE - 999,
                partialObject(1_000, 99_999, 100_000)
            )
        )
        ranges.forEach { (_, _, response) ->
            val body = objectBytes(response.contentLength!!.toInt())
            engine.transport.script(GET, servesHeld(response, body, before = 1_000))
        }

        // When
        val downloads = ranges.map { (range, _, _) -> engine.submitDownload(range) }
        val before = downloads.map { it.handle.snapshot }
        advanceUntilIdle()

        // Then: each counted out of the range's size until its response came, then out of what S3 sends for it
        before shouldBe ranges.map { (_, size, _) -> S3TransferProgress(0, size, WAITING) }
        downloads.map { it.handle.snapshot } shouldBe listOf(
            S3TransferProgress(1_000, 204_800, IN_PROGRESS),
            S3TransferProgress(1_000, 99_000, IN_PROGRESS)
        )
        downloads.forEach { it.operation.cancel() }
    }

    @Test
    fun `a download from an offset asks for the rest and counts out of its size`() = engineTest { engine ->
        // Given: a download of the object from byte 4,000, whose response is bytes 4,000 to 9,999 of 10,000, held
        // after 1,000 of them
        val object10000 = objectBytes(10_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(
            GET,
            servesHeld(partialObject(4_000, 9_999, 10_000), object10000.copyOfRange(4_000, 10_000), 1_000, gate)
        )

        // When
        val download = engine.submitDownload(S3ByteRange.From(4_000))
        val initial = download.handle.snapshot
        val held = settled(engine.coordinator) { download.handle.snapshot }
        gate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: it asked for bytes=4000-, counted out of an unknown total, then 1,000 of 6,000, then 6,000 of 6,000;
        // the data is the rest, and the item has the whole object's size
        engine.transport.gets.single().range shouldBe S3ByteRange.From(4_000)
        initial shouldBe S3TransferProgress(0, null, WAITING)
        held shouldBe S3TransferProgress(1_000, 6_000, IN_PROGRESS)
        download.handle.snapshot shouldBe S3TransferProgress(6_000, 6_000, COMPLETED)
        result.data shouldBe object10000.copyOfRange(4_000, 10_000)
        result.item.size shouldBe 10_000
    }

    @Test
    fun `a download's total is its content length`() = engineTest { engine ->
        // Given: a download with no range, whose 200 of 1,000 bytes holds after 300
        val object1000 = objectBytes(1_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(GET, servesHeld(wholeObject(1_000), object1000, before = 300, gate))

        // When
        val download = engine.submitDownload()
        val initial = download.handle.snapshot
        val held = settled(engine.coordinator) { download.handle.snapshot }
        gate.complete(Unit)
        download.operation.result().shouldBeSuccess()

        // Then: an unknown total, then 300 of 1,000, then 1,000 of 1,000 completed, with no Range asked for
        engine.transport.gets.single().range.shouldBeNull()
        initial shouldBe S3TransferProgress(0, null, WAITING)
        held shouldBe S3TransferProgress(300, 1_000, IN_PROGRESS)
        download.handle.snapshot shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
    }

    @Test
    fun `progress never decreases, also when a download starts over`() = engineTest { engine ->
        // Given: a download that received 600 of 1,000 bytes and was paused; its resume gets a 412, as for a changed
        // object, and the download that follows reports 100, then 800 bytes of the new version
        val v1 = objectBytes(1_000, seed = 1)
        val v2 = objectBytes(1_000, seed = 2)
        val restartGate = CompletableDeferred<Unit>()
        engine.transport.script(
            GET,
            servesHeld(wholeObject(1_000), v1, before = 600),
            throwing(s3Failure(412, "PreconditionFailed")),
            servesHeld(wholeObject(1_000, eTag = ETAG_2), v2, before = 100, restartGate)
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        val paused = settled(engine.coordinator) { download.handle.snapshot }

        // When
        download.operation.resume()
        val restarted = settled(engine.coordinator) { download.handle.snapshot }
        restartGate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: 600 paused, 600 in progress while the new version's attempt is below it, then the whole new version
        paused shouldBe S3TransferProgress(600, 1_000, PAUSED)
        restarted shouldBe S3TransferProgress(600, 1_000, IN_PROGRESS)
        download.handle.snapshot shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
        result.data shouldBe v2
        result.item.eTag shouldBe ETAG_2
    }

    @Test
    fun `after restarting for a smaller object the total is the bytes counted`() = engineTest { engine ->
        // Given: a download without a range that received 900 bytes of 1,000, pinned to "etag-1", then paused
        val v1 = objectBytes(1_000, seed = 1)
        val v2 = objectBytes(100, seed = 2)
        val restartGate = CompletableDeferred<Unit>()
        engine.transport.script(
            GET,
            servesHeld(wholeObject(1_000), v1, before = 900),
            throwing(s3Failure(412, "PreconditionFailed")),
            servesHeld(wholeObject(100, eTag = ETAG_2), v2, before = 0, restartGate)
        )
        val download = engine.submitDownload()
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When: it is resumed, its If-Match download gets 412, and the download that follows takes the response of a
        // 100-byte version, before any of its body, then completes with it
        download.operation.resume()
        val restarted = settled(engine.coordinator) { download.handle.snapshot }
        restartGate.complete(Unit)
        val result = download.operation.result().shouldBeSuccess().data

        // Then: 900 of 900 in progress once the new response is taken, then 900 of 900 completed: no snapshot counts
        // more bytes than its total, and none fewer than before (T9); the data is the new version's 100 bytes
        restarted shouldBe S3TransferProgress(900, 900, IN_PROGRESS)
        download.handle.snapshot shouldBe S3TransferProgress(900, 900, COMPLETED)
        result.data shouldBe v2
    }

    @Test
    fun `error responses map to S3 errors without a retry`() = engineTest { engine ->
        // Given: downloads that S3 answers with 403 AccessDenied, 404 NoSuchKey, a bodiless 404, a bodiless 400, and
        // 416 InvalidRange for a first attempt, a range past the object's end
        val failures = listOf(
            s3Failure(403, "AccessDenied"),
            s3Failure(404, "NoSuchKey"),
            s3Failure(404),
            s3Failure(400),
            s3Failure(416, "InvalidRange")
        )
        failures.forEach { engine.transport.script(GET, throwing(it)) }

        // When
        val downloads = failures.mapIndexed { index, _ ->
            engine.submitDownload(S3ByteRange.From(5_000L).takeIf { index == failures.lastIndex })
        }
        advanceUntilIdle()
        val errors = downloads.map { it.operation.result().shouldBeFailure().error }

        // Then: each failed at its one GetObject with the mapper's error, status and code, never retried
        engine.transport.gets.size shouldBe failures.size
        errors[0].shouldBeInstanceOf<AmplifyS3AccessDeniedException>().message shouldBe
            "S3 denied access. S3 returned HTTP 403 AccessDenied."
        errors[1].shouldBeInstanceOf<AmplifyS3NotFoundException>().message shouldBe
            "The object does not exist. S3 returned HTTP 404 NoSuchKey."
        errors[2].shouldBeInstanceOf<AmplifyS3NotFoundException>().message shouldBe
            "The object or its bucket does not exist. S3 returned HTTP 404 with no error code."
        errors[3].shouldBeInstanceOf<AmplifyS3ServiceException>().statusCode shouldBe 400
        val invalidRange = errors[4].shouldBeInstanceOf<AmplifyS3ServiceException>()
        invalidRange.message shouldBe "The byte range starts at or past the object's end. S3 returned HTTP 416 " +
            "InvalidRange."
        invalidRange.recoverySuggestion shouldBe "Check bytesRange against the object's size: a range must start at " +
            "or before the object's last byte, so an empty object has none; pass no bytesRange to download a whole " +
            "object."
        errors.map { it.statusCode } shouldBe listOf(403, 404, 404, 400, 416)
        errors.map { it.s3ErrorCode } shouldBe listOf("AccessDenied", "NoSuchKey", null, null, "InvalidRange")
        downloads.map { it.handle.state } shouldBe List(failures.size) { FAILED }
    }

    @Test
    fun `a service error is retried with backoff, then fails`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: a download that S3 answers with 503 ServiceUnavailable four times
        repeat(4) { engine.transport.script(GET, throwing(s3Failure(503, "ServiceUnavailable"))) }

        // When: time passes
        val download = engine.submitDownload()
        runCurrent()
        val calls = mutableListOf(engine.transport.gets.size)
        listOf(250L, 500L, 1_000L).forEach { backoff ->
            advanceTimeBy((backoff - 1).milliseconds)
            runCurrent()
            calls += engine.transport.gets.size
            advanceTimeBy(1.milliseconds)
            runCurrent()
            calls += engine.transport.gets.size
        }
        advanceUntilIdle()

        // Then: each retry came after half of its bound, 0.25, 0.5 and 1 s, from the transient tier's 1 + 3, and the
        // fourth failed the download with the mapper's error
        calls shouldBe listOf(1, 1, 2, 2, 3, 3, 4)
        download.operation.result().shouldBeFailure().error.message shouldBe
            "S3 could not complete the request. S3 returned HTTP 503 ServiceUnavailable."
        engine.transport.gets.size shouldBe 4
    }

    @Test
    fun `a network failure is retried from the bytes the attempt kept`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a download whose first attempt's connection drops after 400 of 1,000 bytes, and whose second gets
            // the rest
            val object1000 = objectBytes(1_000)
            engine.transport.script(
                GET,
                servesCut(wholeObject(1_000), object1000, before = 400, droppedConnection()),
                serves(partialObject(400, 999, 1_000), object1000.copyOfRange(400, 1_000))
            )

            // When
            val download = engine.submitDownload()
            runCurrent()
            val afterFailure = download.handle.snapshot
            advanceTimeBy(250.milliseconds)
            runCurrent()
            val result = download.operation.result().shouldBeSuccess().data

            // Then: it waited 0.25 s, its bytes kept (MC 19), and asked for the rest pinned to the first's ETag; the
            // data is the object
            afterFailure shouldBe S3TransferProgress(400, 1_000, WAITING)
            engine.transport.gets.map { it.range } shouldBe listOf(null, S3ByteRange.From(400))
            engine.transport.gets.map { it.ifMatch } shouldBe listOf(null, ETAG_1)
            result.data shouldBe object1000
        }

    @Test
    fun `a cancelled download lets go of its array before its stopped call ends`() = engineTest { engine ->
        // Given: a download of a 1,000-byte object into a sink whose arrays the test sees, holding after 100 bytes; once
        // stopped, its call writes the rest of the body only when the test lets it, as a read blocked on a stalled
        // socket ends at its timeout, then ends when the test lets it
        val recording = RecordingSink()
        val body = objectBytes(1_000)
        val stray = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        engine.transport.script(GET, {
            val response = wholeObject(1_000)
            checkNotNull(counter).respond(response)
            checkNotNull(sink).respond(response)
            checkNotNull(sink).write(0, body, 0, 100)
            checkNotNull(counter).add(100)
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    stray.await()
                    checkNotNull(sink).write(100, body, 100, 900)
                    release.await()
                }
            }
        })
        val download = engine.submitDownload(sink = recording.sink)
        advanceUntilIdle()

        // When: it is cancelled, then its stopped call writes the rest
        download.operation.cancel()
        advanceUntilIdle()
        val atTheCancel = recording.sink.data
        stray.complete(Unit)
        advanceUntilIdle()

        // Then: cancelled, its sink held no array before the call ended, nothing the stray write did made one again,
        // and the response's array was the only one ever made (D48)
        download.handle.state shouldBe CANCELLED
        atTheCancel shouldBe ByteArray(0)
        recording.sink.data shouldBe ByteArray(0)
        recording.arrays.map { it.size } shouldBe listOf(1_000)
        engine.transport.calls.single().ended.shouldBeFalse()
        release.complete(Unit)
        advanceUntilIdle()
        engine.transport.calls.single().ended.shouldBeTrue()
    }

    @Test
    fun `cancel gives cancelled and a cancelled final snapshot`() = engineTest { engine ->
        // Given: a running download that received 40 of 100 bytes
        engine.transport.script(GET, servesHeld(wholeObject(100), objectBytes(100), before = 40))
        val download = engine.submitDownload()
        advanceUntilIdle()

        // When
        download.operation.cancel()
        advanceUntilIdle()

        // Then: cancelled, with Swift's texts, at 40 of 100 bytes, its GetObject cancelled, and the coordinator holds
        // nothing of it
        val error = download.operation.result().shouldBeFailure().error
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
        error.message shouldBe "The download was cancelled."
        error.recoverySuggestion shouldBe "Start the download again."
        download.handle.snapshot shouldBe S3TransferProgress(40, 100, CANCELLED)
        engine.transport.calls.single().cancelled.shouldBeTrue()
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
    }

    @Test
    fun `a size above Int MAX_VALUE minus 8 is a validation error before anything is allocated`() =
        engineTest { engine ->
            // Given: a download into a sink whose allocator records what it is asked for, of an object S3 says is
            // Int.MAX_VALUE − 7 bytes, one more than a ByteArray holds
            val allocations = mutableListOf<Int>()
            val sink = DataSink { size -> ByteArray(size).also { allocations += size } }
            val size = Int.MAX_VALUE - 7L
            engine.transport.script(GET, servesHeld(wholeObject(size), ByteArray(0), before = 0))

            // When
            val download = engine.submitDownload(sink = sink)
            advanceUntilIdle()

            // Then: it failed at the response with the validation error pointing to downloadFile, never retried, and no
            // array was asked for
            val error = download.operation.result().shouldBeFailure().error
                .shouldBeInstanceOf<AmplifyS3ValidationException>()
            error.message shouldBe "The download is 2147483640 bytes, more than the 2147483639 bytes one ByteArray " +
                "holds."
            error.cause.shouldBeNull()
            allocations.shouldBeEmpty()
            engine.transport.gets.size shouldBe 1
            download.handle.snapshot shouldBe S3TransferProgress(0, null, FAILED)
        }

    @Test
    fun `a size of exactly Int MAX_VALUE minus 8 passes the cap, and only its allocation can refuse it`() =
        engineTest { engine ->
            // Given: a download of an object S3 says is Int.MAX_VALUE − 8 bytes, as many as a ByteArray holds, into a
            // sink whose heap can't hold it
            val allocations = mutableListOf<Int>()
            val sink = DataSink { size ->
                allocations += size
                throw OutOfMemoryError("Failed to allocate a $size byte allocation")
            }
            engine.transport.script(GET, servesHeld(wholeObject(Int.MAX_VALUE - 8L), ByteArray(0), before = 0))

            // When
            val download = engine.submitDownload(sink = sink)
            advanceUntilIdle()

            // Then: neither the machine's cap nor the sink's refused it: the sink asked for the array, whose
            // OutOfMemoryError is the validation error, redacted underneath
            val error = download.operation.result().shouldBeFailure().error
                .shouldBeInstanceOf<AmplifyS3ValidationException>()
            error.message shouldBe "The app's memory can't hold the download's 2147483639 bytes."
            error.cause.shouldBeInstanceOf<RedactedCause>()
            allocations shouldBe listOf(Int.MAX_VALUE - 8)
            engine.transport.gets.size shouldBe 1
        }

    @Test
    fun `an OutOfMemoryError at the allocation is a validation error, never retried`() = engineTest { engine ->
        // Given: a download into a sink whose heap can't hold the 8,000,000-byte object S3 sends, and which records
        // every array it is asked for
        val size = 8_000_000
        val requests = mutableListOf<Int>()
        val sink = DataSink { requested ->
            requests += requested
            if (requested >= size) throw OutOfMemoryError("Failed to allocate a $requested byte allocation")
            ByteArray(requested)
        }
        engine.transport.script(GET, serves(wholeObject(size.toLong()), objectBytes(size)))

        // When
        val download = engine.submitDownload(sink = sink)
        advanceUntilIdle()

        // Then: the response's size was the one array asked for, before any of the body (D48); its OutOfMemoryError is
        // the validation error pointing to downloadFile, redacted under it, after one GetObject
        val error = download.operation.result().shouldBeFailure().error
            .shouldBeInstanceOf<AmplifyS3ValidationException>()
        requests shouldBe listOf(size)
        error.message shouldBe "The app's memory can't hold the download's 8000000 bytes."
        error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a smaller " +
            "bytesRange of it."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe OutOfMemoryError::class.java.name
        engine.transport.gets.size shouldBe 1
    }

    @Test
    fun `a size above the sink's ceiling is a validation error before any allocation, never retried`() =
        engineTest { engine ->
            // Given: a download of an 8,000-byte object into a sink whose ceiling is 4,000 bytes, as a device's
            // would be, and which records every array it is asked for
            val allocations = mutableListOf<Int>()
            val sink = DataSink(ceiling = { 4_000 }) { size -> ByteArray(size).also { allocations += size } }
            engine.transport.script(GET, serves(wholeObject(8_000), objectBytes(8_000)))

            // When
            val download = engine.submitDownload(sink = sink)
            advanceUntilIdle()

            // Then: it failed at the response with the ceiling's validation error pointing to downloadFile, with no
            // cause, after one GetObject, and no array was asked for
            val error = download.operation.result().shouldBeFailure().error
                .shouldBeInstanceOf<AmplifyS3ValidationException>()
            error.message shouldBe "The download is 8000 bytes, more than the 4000 bytes of memory one download may " +
                "use in this app."
            error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a smaller " +
                "bytesRange of it."
            error.cause.shouldBeNull()
            allocations.shouldBeEmpty()
            engine.transport.gets.size shouldBe 1
        }

    @Test
    fun `an OutOfMemoryError in the copy, after the allocation, is a validation error, never retried`() =
        engineTest { engine ->
            // Given: a download whose 8,000-byte array is allocated at its response, then whose copy runs out of
            // memory after 4,000 bytes, as an okio segment or one of the SDK's buffers would
            val recording = RecordingSink()
            val outOfMemory = OutOfMemoryError("Failed to allocate a 8208 byte allocation with 0 free bytes")
            engine.transport.script(GET, servesCut(wholeObject(8_000), objectBytes(8_000), 4_000, outOfMemory))

            // When
            val download = engine.submitDownload(sink = recording.sink)
            advanceUntilIdle()

            // Then: the validation error pointing to downloadFile, naming the bytes held, the OutOfMemoryError redacted
            // under it, after one GetObject into the one array, rather than an unknown error whose retry fails again
            val error = download.operation.result().shouldBeFailure().error
                .shouldBeInstanceOf<AmplifyS3ValidationException>()
            error.message shouldBe "The app ran out of memory during the download, after its first 4000 bytes."
            error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a smaller " +
                "bytesRange of it."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe OutOfMemoryError::class.java.name
            engine.transport.gets.size shouldBe 1
            recording.arrays.map { it.size } shouldBe listOf(8_000)
            download.handle.snapshot shouldBe S3TransferProgress(4_000, 8_000, FAILED)
        }

    @Test
    fun `a download's GetObject holds one of the scope's four data-request slots`() = engineTest { engine ->
        // Given: five downloads whose GetObjects each hold after 10 bytes
        val gates = List(5) { CompletableDeferred<Unit>() }
        gates.forEach { gate -> engine.transport.script(GET, servesHeld(wholeObject(100), objectBytes(100), 10, gate)) }

        // When
        val downloads = List(5) { engine.submitDownload() }
        advanceUntilIdle()
        val whileFourRun = engine.transport.gets.size to downloads.last().handle.state
        gates.first().complete(Unit)
        advanceUntilIdle()

        // Then: four ran and the fifth waited for a slot (D45), which it took once the first finished
        whileFourRun shouldBe (4 to WAITING)
        engine.transport.gets.size shouldBe 5
        downloads.first().handle.state shouldBe COMPLETED
        downloads.last().handle.state shouldBe IN_PROGRESS
        gates.drop(1).forEach { it.complete(Unit) }
        downloads.forEach { withClue(it.id) { it.operation.result().shouldBeSuccess() } }
    }
}
