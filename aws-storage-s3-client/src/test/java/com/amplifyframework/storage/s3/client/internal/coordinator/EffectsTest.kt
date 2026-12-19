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
package com.amplifyframework.storage.s3.client.internal.coordinator

import aws.smithy.kotlin.runtime.collections.emptyAttributes
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.client.RecordingCredentialsProvider
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.machines.PartialFileShortened
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ContentRange
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFileErrors
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFiles
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.JvmStagingFiles
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testGet
import com.amplifyframework.storage.s3.client.support.testPut
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.wholeObject
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

/** The effects' one top-level runner, `perform`: what each effect comes back with, and what it does with a throw. */
@OptIn(ExperimentalCoroutinesApi::class)
class EffectsTest {
    private val tag = AttemptTag(TransferId("transfer"), 0, 1)
    private val target = ObjectTarget(photos, "private/us-east-1:abcd/a.txt", accelerate = false)

    private fun attempt(request: AttemptRequest, transport: FakeTransport) =
        EffectRequest.Attempt(tag, request, transport, ProgressCounter(tag, null) {})

    // The error an attempt failed with.
    private fun EffectOutcome.failure(): Throwable =
        shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>().error

    @Test
    fun `a key resolves with its client's identity ID provider`() = runTest(timeout = 10.seconds) {
        // Given
        val context = testContext(IdentityIdProvider { "us-east-1:abcd" })

        // When
        val outcome = perform(EffectRequest.ResolveKey(S3Path.fromIdentityId { "private/$it/a.txt" }, context))

        // Then
        outcome shouldBe EffectOutcome.Resolved("private/us-east-1:abcd/a.txt")
    }

    @Test
    fun `a provider's own CancellationException while the effect runs is a failure, not the effect's cancellation`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that throws a CancellationException of its own, as a withTimeout inside it would
            val context = testContext(IdentityIdProvider { throw CancellationException("Its own timeout.") })

            // When
            val outcome = perform(EffectRequest.ResolveKey(S3Path.fromIdentityId { "private/$it/a.txt" }, context))

            // Then: the credentials failure path resolution makes of it
            outcome.shouldBeInstanceOf<EffectOutcome.Failed>().error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
        }

    @Test
    fun `an Error from the app's code is an unexpected failure with a redacted cause`() =
        runTest(timeout = 10.seconds) {
            // Given: a path function that throws an Error naming the identity ID, which path resolution lets through
            val context = testContext(IdentityIdProvider { "us-east-1:abcd" })
            val path = S3Path.fromIdentityId { throw StackOverflowError("Too deep for $it") }

            // When
            val outcome = perform(EffectRequest.ResolveKey(path, context))

            // Then: an unknown error, its cause a surrogate that names only the class
            val error = outcome.shouldBeInstanceOf<EffectOutcome.Failed>().error
            error.shouldBeInstanceOf<AmplifyS3UnknownException>()
            error.message shouldBe "The transfer's work failed unexpectedly."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe StackOverflowError::class.java.name
            error.stackTraceToString() shouldNotContain "us-east-1:abcd"
        }

    @Test
    fun `an effect whose own job is cancelled throws its cancellation, so it reports cancelled`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that waits
            val waiting = CompletableDeferred<String>()
            val context = testContext(IdentityIdProvider { waiting.await() })

            // When: the effect's job is cancelled while it waits
            var returned: EffectOutcome? = null
            var thrown: Throwable? = null
            val effect = launch {
                try {
                    returned = perform(EffectRequest.ResolveKey(S3Path.fromIdentityId { "private/$it/a.txt" }, context))
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            runCurrent()
            effect.cancel()
            advanceUntilIdle()

            // Then: perform returned nothing, failure or other, and threw the cancellation
            returned.shouldBeNull()
            thrown.shouldBeInstanceOf<CancellationException>()
        }

    @Test
    fun `an attempt's own CancellationException, its job still running, is a foreign cancellation, not a stop`() =
        runTest(timeout = 10.seconds) {
            // Given: a transport whose PutObject throws a CancellationException of its own, as a withTimeout in a
            // credentials provider would, while the attempt's job runs
            val timeout = CancellationException("Its own timeout.")
            val transport = FakeTransport().apply { script(PUT, throwing(timeout)) }

            // When
            val outcome = perform(attempt(testPut(), transport))

            // Then: a failure the retry policy counts, holding the transport's instance, for D6 to blame its provider
            val error = outcome.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome
                .shouldBeInstanceOf<AttemptOutcome.Failed>().error
            error.shouldBeInstanceOf<ForeignCancellation>().cause shouldBeSameInstanceAs timeout
            error.message shouldBe "The request was cancelled unexpectedly."
        }

    @Test
    fun `a download attempt opens its sink and cuts it to the bytes it keeps before it sends, then writes on`() =
        runTest(timeout = 10.seconds) {
            // Given: a sink that records its opens, cuts and writes, and a transport whose GetObject records the calls
            // made so far and writes its body's 60 bytes at its sink's position 0, as the SDK transport does
            val calls = mutableListOf<String>()
            val sink = object : DownloadSink {
                override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                    calls += "write $position"
                }

                override fun truncate(size: Long) {
                    calls += "truncate $size"
                }

                override fun force() = Unit

                override fun open() {
                    calls += "open"
                }
            }
            val response = ObjectResponse(206, "\"pin\"", null, 60, ContentRange(40, 99, 100), null, null, emptyMap())
            val transport = FakeTransport().apply {
                script(GET, {
                    calls += "get"
                    checkNotNull(this.sink).write(0, ByteArray(60), 0, 60)
                    GetOutcome(response, 60)
                })
            }

            // When: an attempt resumes with 40 bytes kept
            val outcome = perform(attempt(testGet(sink = sink, from = 40), transport))

            // Then: the sink was opened, so a partial file is made and a refusal comes before the request (spike S13),
            // then cut to 40 bytes, and the body's first byte went at byte 40
            calls shouldBe listOf("open", "truncate 40", "get", "write 40")
            outcome shouldBe EffectOutcome.Attempted(AttemptOutcome.Get(GetOutcome(response, 60)))
        }

    @Test
    fun `a download attempt's sink puts its body where its response does, and writes nothing it doesn't take`() =
        runTest(timeout = 10.seconds) {
            // Given: a transfer's sink holding 400 bytes of a pinned 1,000-byte object, and resumed attempts that S3
            // answers with the rest, an endpoint with the whole object, from another byte, and with another version;
            // and a resumed attempt of bytes 0 to 999, which hold at most 1,000 bytes, that an endpoint answers with a
            // 206 without Content-Range whose 5,000 bytes would run past them
            val object1000 = objectBytes(1_000)
            val other = objectBytes(1_000, seed = 9)
            val resumed = AttemptRequest.Get(
                GetRequest(target, S3ByteRange.From(400), ETAG_1),
                DataSink(),
                from = 400,
                expected = null,
                wholeObject = true
            )
            val ranged = resumed.copy(
                request = GetRequest(target, S3ByteRange.Closed(400, 999), ETAG_1),
                expected = 600,
                wholeObject = false,
                limit = 1_000
            )
            val runsOn = partialObject(400, 999, 1_000).copy(contentRange = null, contentLength = 5_000)
            val cases = listOf(
                Triple(resumed, partialObject(400, 999, 1_000), object1000.copyOfRange(400, 1_000)),
                Triple(resumed, wholeObject(1_000), object1000),
                Triple(resumed, partialObject(350, 999, 1_000), other.copyOfRange(350, 1_000)),
                Triple(resumed, partialObject(400, 999, 1_000, eTag = ETAG_2), other.copyOfRange(400, 1_000)),
                Triple(ranged, runsOn, objectBytes(5_000, seed = 9))
            )

            // When: each body goes through an attempt that kept the 400 bytes, and the sink is cut to its data
            val results = cases.map { (request, response, body) ->
                val sink = DataSink().apply {
                    reserve(1_000)
                    write(0, object1000, 0, 400)
                }
                val transport = FakeTransport().apply { script(GET, serves(response, body)) }
                perform(attempt(request.copy(sink = sink), transport))
                sink.force()
                sink.data
            }

            // Then: the rest went on after the kept bytes, and the whole object over them from its byte 0, both making
            // the object; the other start's, the other version's and the longer body's wrote nothing, so the kept
            // bytes stand
            results[0] shouldBe object1000
            results[1] shouldBe object1000
            results[2] shouldBe object1000.copyOf(400)
            results[3] shouldBe object1000.copyOf(400)
            results[4] shouldBe object1000.copyOf(400)
        }

    @Test
    fun `a download sink that can't be cut or forced fails as a local file, never the network`() =
        runTest(timeout = 10.seconds) {
            // Given: a partial file on storage the kernel remounted read-only, which can be neither cut nor forced,
            // and a transport with nothing scripted
            val readOnly = IOException("/data/user/0/com.example/files/.a.txt.part: Read-only file system")
            val sink = object : DownloadSink {
                override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

                override fun truncate(size: Long): Unit = throw readOnly

                override fun force(): Unit = throw readOnly
            }
            val transport = FakeTransport()

            // When: an attempt resumes into it, and a checkpoint forces it
            val attempted = perform(attempt(testGet(sink = sink, from = 40), transport))
            val checkpointed = perform(EffectRequest.Checkpoint(tag, sink, 40))

            // Then: each failed as a local file, which the retry policy never takes for a request with no response;
            // the cause is a surrogate of the sink's error, and the attempt sent nothing
            val failures = listOf(
                attempted.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome
                    .shouldBeInstanceOf<AttemptOutcome.Failed>().error,
                checkpointed.shouldBeInstanceOf<EffectOutcome.Failed>().error
            )
            failures.forEach { error ->
                error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
                error.message shouldBe "The downloaded file could not be written."
                error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe IOException::class.java.name
            }
            transport.calls.shouldBeEmpty()
        }

    @Test
    fun `an OutOfMemoryError in a downloadData attempt, thrown or a cause, is its sink's validation error`() =
        runTest(timeout = 10.seconds) {
            // Given: GetObjects that run out of memory: the error thrown, the cause of an I/O error, the
            // RedactedCause.MAX_DEPTH-th throwable of its chain, and the one after it
            val outOfMemory = OutOfMemoryError("Failed to allocate a 8208 byte allocation with 0 free bytes")
            val nested = { depth: Int ->
                (1 until depth).fold<Int, Throwable>(outOfMemory) { cause, level ->
                    IllegalStateException("Level $level.", cause)
                }
            }
            val found = listOf(
                outOfMemory,
                IOException("unexpected end of stream", outOfMemory),
                nested(RedactedCause.MAX_DEPTH)
            )
            val tooDeep = nested(RedactedCause.MAX_DEPTH + 1)

            // When: each fails an attempt into a downloadData sink that keeps 400 bytes, and the error thrown fails one
            // into another sink, which stands for a file's
            val sinks = List(4) {
                DataSink().apply {
                    reserve(1_000)
                    write(0, objectBytes(1_000), 0, 400)
                }
            }
            val failures = (found + tooDeep).zip(sinks) { failure, sink ->
                val transport = FakeTransport().apply { script(GET, throwing(failure)) }
                perform(attempt(testGet(sink = sink, from = 400), transport)).failure()
            }
            val otherSink = perform(attempt(testGet(), FakeTransport().apply { script(GET, throwing(outOfMemory)) }))
                .failure()

            // Then: the first three are the sink's validation error pointing to downloadFile, naming the bytes it
            // holds, the OutOfMemoryError redacted under it, so never retried; the one past the depth, and the other
            // sink's, are as thrown; and each sink keeps its bytes for a stopped attempt's resume
            failures.take(3).forEach { error ->
                error.shouldBeInstanceOf<AmplifyS3ValidationException>()
                error.message shouldBe "The app ran out of memory during the download, after its first 400 bytes."
                error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a smaller " +
                    "bytesRange of it."
                error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe OutOfMemoryError::class.java.name
            }
            failures.last() shouldBeSameInstanceAs tooDeep
            otherSink shouldBeSameInstanceAs outOfMemory
            sinks.map { it.held } shouldBe List(4) { 400L }
        }

    @Test
    fun `an OutOfMemoryError while a downloadData sink has no array is as thrown, as when a thread can't start`() =
        runTest(timeout = 10.seconds) {
            // Given: a first attempt's GetObject that runs out of memory before any response, as an engine's thread
            // that can't start would, into a sink no response sized yet, and into one sized for an empty object
            val outOfMemory = OutOfMemoryError("pthread_create (1040KB stack) failed: Try again")
            val sinks = listOf(DataSink(), DataSink().apply { reserve(0) })

            // When
            val failures = sinks.map { sink ->
                val transport = FakeTransport().apply { script(GET, throwing(outOfMemory)) }
                perform(attempt(testGet(sink = sink), transport)).failure()
            }

            // Then: each is the error as thrown, which the retry policy takes for an unknown one: the download holds no
            // memory to blame, so downloadFile would fail the same way
            failures.forEach { it shouldBeSameInstanceAs outOfMemory }
        }

    @Test
    fun `the credentials provider's OutOfMemoryError while a DataSink has an array is the sink's error alone`() =
        runTest(timeout = 10.seconds) {
            // Given: a client's credentials provider that runs out of memory, which each GetObject calls as the SDK
            // does; a resumed attempt's sink that holds 400 bytes, and a first attempt's that has no array yet
            val outOfMemory = OutOfMemoryError("Failed to allocate a 8208 byte allocation with 0 free bytes")
            val provider = RecordingCredentialsProvider(AwsCredentialsProvider { throw outOfMemory })
            val transport = FakeTransport().apply {
                script(GET, { provider.resolve(emptyAttributes()) }, { provider.resolve(emptyAttributes()) })
            }
            val holding = DataSink().apply {
                reserve(1_000)
                write(0, objectBytes(1_000), 0, 400)
            }

            // When: each runs with a recorder of its own in its context, as the coordinator launches an attempt
            val resumed = withContext(CredentialsRecorder()) {
                perform(attempt(testGet(sink = holding, from = 400), transport))
            }
            val first = withContext(CredentialsRecorder()) { perform(attempt(testGet(sink = DataSink()), transport)) }

            // Then: the resumed one is the sink's validation error with no provider's failure beside it, which would
            // win in the policy and the mapper as a credentials error (D6); the first, whose download holds no memory,
            // keeps the provider's failure
            resumed.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
                .run {
                    error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                        "The app ran out of memory during the download, after its first 400 bytes."
                    providerFailure.shouldBeNull()
                }
            first.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
                .run {
                    error shouldBeSameInstanceAs outOfMemory
                    providerFailure shouldBeSameInstanceAs outOfMemory
                }
        }

    @Test
    fun `an attempt's failure is the transport's error as thrown, and its success is its call's value`() =
        runTest(timeout = 10.seconds) {
            // Given: a transport whose first PutObject fails, as the network would, and whose second succeeds
            val failure = IOException("Connection reset")
            val transport = FakeTransport().apply {
                script(PUT, throwing(failure), returning(PutOutcome("\"etag\"", "v1")))
            }

            // When
            val failed = perform(attempt(testPut(), transport))
            val succeeded = perform(attempt(testPut(), transport))

            // Then: the same instance, for the retry policy to classify, and the success's value
            failed.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
                .error shouldBeSameInstanceAs failure
            succeeded shouldBe EffectOutcome.Attempted(
                AttemptOutcome.Put(PutOutcome("\"etag\"", "v1"))
            )
        }

    @Test
    fun `an attempt's failure carries what the credentials provider threw in it, from its effect's own recorder`() =
        runTest(timeout = 10.seconds) {
            // Given: a client's credentials provider that fails, which a PutObject calls as the SDK does, and a
            // transport whose second PutObject fails on its own
            val unreachable = IllegalStateException("Cognito is unreachable.", IOException("reset"))
            val provider = RecordingCredentialsProvider(AwsCredentialsProvider { throw unreachable })
            val transport = FakeTransport().apply {
                script(PUT, { provider.resolve(emptyAttributes()) }, throwing(IOException("Connection reset")))
            }

            // When: each runs with a recorder of its own in its context, as the coordinator launches an attempt
            val recorded = withContext(CredentialsRecorder()) { perform(attempt(testPut(), transport)) }
            val ownFailure = withContext(CredentialsRecorder()) { perform(attempt(testPut(), transport)) }

            // Then: the first carries the provider's failure besides the request's, the same instance; the second, whose
            // provider wasn't called, none
            recorded.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
                .run {
                    error shouldBeSameInstanceAs unreachable
                    providerFailure shouldBeSameInstanceAs unreachable
                }
            ownFailure.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
                .providerFailure.shouldBeNull()
        }

    @Test
    fun `ListParts pages until the last page, a marker that doesn't pass the last one, or 10,000 pages`() =
        runTest(timeout = 10.seconds) {
            // Given: three transports: one whose second page is the last, one whose third page gives the first page's
            // marker again, which doesn't pass the second page's, and one whose pages never end
            val request = AttemptRequest.ListParts(ListPartsRequest(target, "upload-1"))
            val ending = FakeTransport().apply {
                script(
                    LIST_PARTS,
                    returning(PartsPage(listOf(part(1), part(2)), 2)),
                    returning(PartsPage(listOf(part(3)), null))
                )
            }
            val repeating = FakeTransport().apply {
                script(
                    LIST_PARTS,
                    returning(PartsPage(listOf(part(1)), 1)),
                    returning(PartsPage(listOf(part(2)), 2)),
                    returning(PartsPage(listOf(part(3)), 1))
                )
            }
            var page = 0
            val endless = FakeTransport().apply {
                script(LIST_PARTS, *Array<Answer>(MAXIMUM_PART_PAGES + 1) { { PartsPage(emptyList(), ++page) } })
            }

            // When
            val ended = perform(attempt(request, ending))
            val repeated = perform(attempt(request, repeating))
            perform(attempt(request, endless))

            // Then: every part of the pages read, each page asked after the last one's marker
            ended shouldBe EffectOutcome.Attempted(AttemptOutcome.PartsListed(listOf(part(1), part(2), part(3))))
            ending.calls.map { it.marker } shouldBe listOf(null, 2)
            repeated shouldBe EffectOutcome.Attempted(AttemptOutcome.PartsListed(listOf(part(1), part(2), part(3))))
            repeating.calls.size shouldBe 3
            endless.calls.size shouldBe MAXIMUM_PART_PAGES
        }

    @Test
    fun `ListParts keeps each part number once, in number order, and stops at a marker that goes back`() =
        runTest(timeout = 10.seconds) {
            // Given: an endpoint other than S3 whose pages list parts out of order, list part 2 twice, and whose second
            // page's marker, 1, goes back past the first page's, 2 (spike J4's BACKWARDS shape)
            val request = AttemptRequest.ListParts(ListPartsRequest(target, "upload-1"))
            val twice = ListedPart(2, 1_024, "\"again\"")
            val backwards = FakeTransport().apply {
                script(
                    LIST_PARTS,
                    returning(PartsPage(listOf(part(2), part(1)), 2)),
                    returning(PartsPage(listOf(part(4), twice, part(3)), 1)),
                    returning(PartsPage(listOf(part(5)), null))
                )
            }

            // When
            val listed = perform(attempt(request, backwards))

            // Then: two pages read, the third never asked for; each part once, its first listing, in number order, as
            // PartsListed promises
            listed shouldBe EffectOutcome.Attempted(
                AttemptOutcome.PartsListed(listOf(part(1), part(2), part(3), part(4)))
            )
            backwards.calls.map { it.marker } shouldBe listOf(null, 2)
        }

    @Test
    fun `a checkpoint forces its sink, a delete deletes its file, and an abort's failure is the transport's`() =
        runTest(timeout = 10.seconds) {
            // Given: a sink that counts its forces, a file, and a transport whose abort fails
            var forces = 0
            val sink = object : DownloadSink {
                override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

                override fun truncate(size: Long) = Unit

                override fun force() {
                    forces += 1
                }
            }
            val file = Files.createTempFile("partial", ".part").toFile()
            val refusal = IOException("Connection reset")
            val transport = FakeTransport().apply { script(ABORT, throwing(refusal)) }

            // When
            val checkpointed = perform(EffectRequest.Checkpoint(tag, sink, 8_388_608))
            val deleted = perform(EffectRequest.DeleteFile(file))
            val aborted = perform(EffectRequest.Abort(AbortRequest(target, "upload-1"), transport))

            // Then
            checkpointed shouldBe EffectOutcome.Checkpointed(8_388_608)
            forces shouldBe 1
            deleted shouldBe EffectOutcome.Deleted
            file.exists().shouldBeFalse()
            aborted.shouldBeInstanceOf<EffectOutcome.AbortFailed>().error shouldBeSameInstanceAs refusal
        }

    @Test
    fun `an inspection gives its inspector's identity, and its refusal as it is`() = runTest(timeout = 10.seconds) {
        // Given: an inspector that identifies one file and refuses another as missing
        val identity = SourceIdentity(size = 7, mtimeNs = 1, ctimeNs = 2, inode = 3, device = 65_056, mode = 0x81A4)
        val missing = UploadSourceErrors.missing()
        val inspector = object : FileInspector {
            override fun inspect(file: File): SourceIdentity = if (file.name == "a.txt") identity else throw missing

            override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File) = stored == now
        }

        // When
        val inspected = perform(EffectRequest.Inspect(File("/data/a.txt"), inspector))
        val refused = perform(EffectRequest.Inspect(File("/data/b.txt"), inspector))

        // Then: the identity, and the inspector's own local-file error
        inspected shouldBe EffectOutcome.Inspected(identity)
        refused.shouldBeInstanceOf<EffectOutcome.Failed>().error shouldBeSameInstanceAs missing
    }

    @Test
    fun `the staging effect writes its source as its name in its directory, and a short volume fails it unwritten`() =
        runTest(timeout = 10.seconds) {
            // Given: a staging directory not made yet, and files with room for 4 bytes
            val directory = File(Files.createTempDirectory("staging").toFile(), "7854079d79d63ca3")
            val files = JvmStagingFiles { 4 }
            val stage = { bytes: ByteArray, name: String ->
                EffectRequest.Stage(StagingSource.Bytes(bytes), name, { directory }, files)
            }

            // When: 4 bytes are staged, then 5
            val staged = perform(stage(byteArrayOf(1, 2, 3, 4), "a.data"))
            val refused = perform(stage(ByteArray(5), "b.data"))

            // Then: the first is in its file, in the directory the effect made; the second fails as the local file's,
            // naming no path, and leaves no file
            staged shouldBe EffectOutcome.Staged(File(directory, "a.data"))
            File(directory, "a.data").readBytes() shouldBe byteArrayOf(1, 2, 3, 4)
            val error = refused.shouldBeInstanceOf<EffectOutcome.Failed>().error
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
            listOf(error.message, error.recoverySuggestion).forEach { it.orEmpty() shouldNotContain directory.path }
            File(directory, "b.data").exists().shouldBeFalse()
            files.needed shouldBe listOf(4L, 5L)
        }

    @Test
    fun `a file download's check, free space and rename go through its files, their refusals as they are`() =
        runTest(timeout = 10.seconds) {
            // Given: files that pass one local file and refuse another, answer a free-space question and rename
            val refusal = DownloadFileErrors.missingDirectory()
            val calls = mutableListOf<String>()
            val files = object : DownloadFiles {
                override fun checkDestination(local: File) {
                    calls += "check ${local.name}"
                    if (local.name == "b.txt") throw refusal
                }

                override fun availableBytes(directory: File): Long? = 4_096L.also { calls += "space ${directory.name}" }

                override fun move(partial: File, local: File): Long = 7L.also { calls += "move ${partial.name}" }
            }

            // When
            val checked = perform(EffectRequest.CheckDestination(File("/data/a.txt"), files))
            val refused = perform(EffectRequest.CheckDestination(File("/data/b.txt"), files))
            val space = perform(EffectRequest.FreeSpace(File("/data"), files))
            val moved = perform(EffectRequest.Move(File("/data/.a.part"), File("/data/a.txt"), files))

            // Then: each answers with its files' answer, a refusal as the files' own local-file error
            checked shouldBe EffectOutcome.DestinationChecked
            refused.shouldBeInstanceOf<EffectOutcome.Failed>().error shouldBeSameInstanceAs refusal
            space shouldBe EffectOutcome.SpaceChecked(4_096)
            moved shouldBe EffectOutcome.Moved(7)
            calls shouldBe listOf("check a.txt", "check b.txt", "space data", "move .a.part")
        }

    @Test
    fun `a checkpoint gives the bytes its sink holds once durable, fewer for a partial file something cut`() =
        runTest(timeout = 10.seconds) {
            // Given: a partial file of 300 bytes, which a checkpoint of 500 asks about, and one of 300 asks about
            val file = Files.createTempFile("partial", ".part").toFile().apply { writeBytes(ByteArray(300)) }
            val sink = PartialFileSink(file)

            // When
            val short = perform(EffectRequest.Checkpoint(tag, sink, 500))
            val whole = perform(EffectRequest.Checkpoint(tag, sink, 300))

            // Then: the bytes it holds of those asked, durable
            short shouldBe EffectOutcome.Checkpointed(300)
            whole shouldBe EffectOutcome.Checkpointed(300)
            file.delete()
        }

    @Test
    fun `an attempt whose partial file holds fewer bytes than it kept sends nothing, and says what it holds`() =
        runTest(timeout = 10.seconds) {
            // Given: a partial file of 250 bytes, an attempt that kept 600, and a transport with nothing scripted
            val file = Files.createTempFile("partial", ".part").toFile().apply { writeBytes(ByteArray(250)) }
            val transport = FakeTransport()

            // When
            val outcome = perform(attempt(testGet(sink = PartialFileSink(file), from = 600), transport))

            // Then: the attempt failed with the bytes the partial holds, which the machine goes on from, before any
            // request; the file is as it was
            val failed = outcome.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome
                .shouldBeInstanceOf<AttemptOutcome.Failed>()
            failed.error.shouldBeInstanceOf<PartialFileShortened>().held shouldBe 250
            transport.calls.shouldBeEmpty()
            file.length() shouldBe 250
            file.delete()
        }

    @Test
    fun `an attempt releases its sink at its end, whatever it came to`() = runTest(timeout = 10.seconds) {
        // Given: a sink that counts its releases, and a transport whose first GetObject serves a body and whose second
        // fails
        var releases = 0
        val sink = object : DownloadSink {
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

            override fun truncate(size: Long) = Unit

            override fun force() = Unit

            override fun release() {
                releases += 1
            }
        }
        val transport = FakeTransport().apply {
            script(GET, serves(wholeObject(10), objectBytes(10)), throwing(IOException("Connection reset")))
        }

        // When
        val served = perform(attempt(testGet(sink = sink), transport))
        val failed = perform(attempt(testGet(sink = sink), transport))

        // Then: one release each, after its body or its failure, so a paused download holds no file open
        served.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Get>()
        failed.shouldBeInstanceOf<EffectOutcome.Attempted>().outcome.shouldBeInstanceOf<AttemptOutcome.Failed>()
        releases shouldBe 2
    }

    private fun part(number: Int) = ListedPart(number, 5_242_880, "\"etag-$number\"")
}
