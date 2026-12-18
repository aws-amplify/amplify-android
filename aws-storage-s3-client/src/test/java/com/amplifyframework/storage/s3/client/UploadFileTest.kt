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
import androidx.work.WorkInfo
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.api.UPLOAD_STALL_TIMEOUT_SUGGESTION
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * uploadFile through a client, on the engine's coordinator with a fake transport and virtual time (§5.15, §4.7): the
 * request, the value, the checks before it returns and their order after, routing at the threshold, pause, resume and
 * cancel, retries, the watchdog and how the run gate moves it (§5.8, gate 0c), the file checked again before each later
 * attempt, and the hold that keeps the process for it (§5.9). Swift's UploadFileTests and UploadFileFailureTests
 * ported by name where they port. Robolectric, since a client builds an SDK client.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UploadFileTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)
    private val sixty = S3StallTimeout.Interval(60.seconds)
    private val twenty = S3StallTimeout.Interval(20.seconds)
    private val verdicts = VerdictInspector()
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    // A hidden process whose hold run is attached, so the gate is open (§5.8).
    private val underHold = RunGate(GrantState(visible = false, holdAttached = true, epoch = 0), usable)

    // The JVM's inspections, recorded, with an identity rule that answers [same], recording what it is asked.
    private class VerdictInspector(var same: Boolean = true) : FileInspector {
        val inspected = mutableListOf<SourceIdentity>()
        val asked = mutableListOf<Triple<SourceIdentity, SourceIdentity, File>>()

        override fun inspect(file: File): SourceIdentity = JvmFileInspector.inspect(file).also { inspected += it }

        override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean =
            same.also { asked += Triple(stored, now, file) }
    }

    // The JVM's inspector, but for files named [name], whose size it gives as one byte more than 10,000 parts of 5 GiB
    // hold, as no test can write.
    private fun oversized(name: String) = object : FileInspector {
        override fun inspect(file: File): SourceIdentity = JvmFileInspector.inspect(file).let {
            if (file.name == name) it.copy(size = 10_000L * 5 * 1024 * 1024 * 1024 + 1) else it
        }

        override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean =
            JvmFileInspector.isSameFile(stored, now, file)
    }

    // A client on the engine, its transfers through the engine's fake transport.
    private fun EngineHarness.client(options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()) =
        testClient(options = options, runtime = runtime)

    // A file of [size] known bytes.
    private fun file(size: Int = 100, name: String = "photo.jpg"): File =
        folder.newFile(name).apply { writeBytes(ByteArray(size) { (it % 251).toByte() }) }

    private val FakeTransport.Call.put: PutRequest
        get() = request as PutRequest

    private val FakeTransport.Call.region: UploadBody.FileRegion
        get() = body as UploadBody.FileRegion

    // The operation's latest snapshot.
    private suspend fun S3Operation<*>.snapshot(): S3TransferProgress = progress.first()

    // Moves virtual time to [seconds] from the test's start, and runs what is due then.
    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).toLong() - currentTime)
        runCurrent()
    }

    // MARK: The request and the value

    @Test
    fun `an upload sends one PutObject of its file with its headers, and its value is the object`() =
        engineTest { engine ->
            // Given: a client, and a 100-byte file
            engine.transport.script(PUT, returning(PutOutcome("\"etag\"", "version-1")))
            val client = engine.client()
            val local = file(100)
            val options = S3UploadFileOptions {
                contentType = "image/jpeg"
                metadata = mapOf("camera" to "X100", "caption" to "Café")
            }

            // When
            val operation = client.uploadFile(path, local, options)
            val result = operation.result()

            // Then: one PutObject of the key in the client's bucket, of the whole file, with the content type and the
            // metadata as given, which the transport encodes
            val call = engine.transport.calls.single()
            call.put shouldBe PutRequest(
                target = ObjectTarget(bucketScope, KEY, accelerate = false),
                contentType = "image/jpeg",
                metadata = mapOf("camera" to "X100", "caption" to "Café"),
                sse = null,
                contentLength = 100
            )
            call.region.run {
                file shouldBe local
                start shouldBe 0
                endInclusive shouldBe 99
            }

            // And: the value is the object: the key, the file's size, S3's ETag and version ID, the content type as
            // sent and the metadata as given, no date; the final snapshot is all of it, completed
            result.shouldBeSuccess().data shouldBe S3UploadResult(
                S3Item(
                    path = KEY,
                    size = 100,
                    eTag = "\"etag\"",
                    contentType = "image/jpeg",
                    metadata = mapOf("camera" to "X100", "caption" to "Café"),
                    versionId = "version-1"
                )
            )
            operation.progress.toList() shouldBe listOf(S3TransferProgress(100, 100, S3TransferState.COMPLETED))
        }

    @Test
    fun `the content type is octet-stream unless the options give one, and the value reports what was sent`() =
        engineTest { engine ->
            // Given: two uploads, one without a content type
            engine.transport.script(PUT, putSucceeds(), putSucceeds())
            val client = engine.client()

            // When
            val plain = client.uploadFile(path, file(10, "plain.bin")).result().shouldBeSuccess().data
            val typed = client.uploadFile(
                path,
                file(10, "typed.txt"),
                S3UploadFileOptions {
                    contentType = "text/plain"
                }
            )
                .result().shouldBeSuccess().data

            // Then: application/octet-stream is sent and reported for the first (D17), the option for the second
            engine.transport.calls.map { it.put.contentType } shouldBe listOf("application/octet-stream", "text/plain")
            plain.item.contentType shouldBe "application/octet-stream"
            typed.item.contentType shouldBe "text/plain"
        }

    @Test
    fun `SSE goes on the PutObject, with its KMS key`() = engineTest { engine ->
        // Given: uploads with SSE-S3, SSE-KMS and a customer managed key, and none
        val encryptions = listOf(
            S3ServerSideEncryption.AES256,
            S3ServerSideEncryption.AWS_KMS,
            S3ServerSideEncryption.awsKms("alias/uploads"),
            null
        )
        engine.transport.script(PUT, *Array(encryptions.size) { putSucceeds() })
        val client = engine.client()

        // When
        encryptions.forEachIndexed { index, sse ->
            client.uploadFile(path, file(10, "file-$index.bin"), S3UploadFileOptions { serverSideEncryption = sse })
                .result().shouldBeSuccess()
        }

        // Then: each is one PutObject carrying its SSE, a small file with it is never multipart (D16)
        engine.transport.calls.map { it.operation } shouldBe List(encryptions.size) { PUT }
        engine.transport.calls.map { it.put.sse } shouldBe encryptions
    }

    @Test
    fun `acceleration comes from the options, else the client`() = engineTest { engine ->
        // Given: a client that accelerates, and one that doesn't
        engine.transport.script(PUT, *Array(3) { putSucceeds() })
        val accelerated = engine.client(AmplifyS3ClientOptions { useAccelerateEndpoint = true })
        val plain = engine.client()

        // When: the first uploads with no option and with false; the second with true
        accelerated.uploadFile(path, file(10, "a.bin")).result().shouldBeSuccess()
        accelerated.uploadFile(path, file(10, "b.bin"), S3UploadFileOptions { useAccelerateEndpoint = false })
            .result().shouldBeSuccess()
        plain.uploadFile(path, file(10, "c.bin"), S3UploadFileOptions { useAccelerateEndpoint = true })
            .result().shouldBeSuccess()

        // Then
        engine.transport.calls.map { it.put.target.accelerate } shouldBe listOf(true, false, true)
    }

    @Test
    fun `the bucket comes from the options, and one that isn't valid fails before the call returns`() =
        engineTest { engine ->
            // Given: a client
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val other = S3Bucket.fromBucketInfo(S3BucketInfo("other-bucket", "eu-west-1"))

            // When: one upload names another bucket, one a buckets name the client lacks, and one a dotted bucket
            // with acceleration
            val elsewhere = client.uploadFile(path, file(10), S3UploadFileOptions { bucket = other })
            val unknown = client.uploadFile(
                path,
                file(10, "b.bin"),
                S3UploadFileOptions {
                    bucket = S3Bucket.fromOutputs("missing")
                }
            )
            val dotted = client.uploadFile(
                path,
                file(10, "c.bin"),
                S3UploadFileOptions {
                    bucket = S3Bucket.fromBucketInfo(S3BucketInfo("my.bucket", "us-east-1"))
                    useAccelerateEndpoint = true
                }
            )
            val states = listOf(unknown.state, dotted.state)

            // Then: the first goes to its bucket and region, on that scope's coordinator; the other two had failed
            // already as the call returned, validation and configuration, and built no coordinator
            elsewhere.result().shouldBeSuccess()
            engine.transport.calls.single().put.target.scope shouldBe ScopeKey.of("other-bucket", "eu-west-1")
            states shouldBe listOf(S3TransferState.FAILED, S3TransferState.FAILED)
            unknown.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>()
            dotted.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            engine.runtime.registry.all.map { it.scope } shouldBe listOf(ScopeKey.of("other-bucket", "eu-west-1"))
        }

    // MARK: The checks and their order

    @Test
    fun `an invalid stall value returns an already-failed operation, after the bucket and ahead of a missing file`() =
        engineTest { engine ->
            // Given: a client, a file that isn't there, and three stall timeouts that aren't positive and finite
            val client = engine.client()
            val missing = File(folder.root, "missing.jpg")
            val timeouts = listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE)

            timeouts.forEach { duration ->
                withClue(duration) {
                    // When
                    val operation = client.uploadFile(
                        path,
                        missing,
                        S3UploadFileOptions {
                            progressStallTimeout = S3StallTimeout.Interval(duration)
                        }
                    )

                    // Then: failed as the call returned, at 0 bytes with no total, with the upload's suggestion, not
                    // the missing file's error
                    operation.state shouldBe S3TransferState.FAILED
                    operation.progress.toList() shouldBe listOf(S3TransferProgress(0, null, S3TransferState.FAILED))
                    operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().run {
                        message shouldBe "progressStallTimeout is $duration; it must be finite and greater than 0."
                        recoverySuggestion shouldBe UPLOAD_STALL_TIMEOUT_SUGGESTION
                    }
                }
            }

            // And: with a bucket the client lacks too, the bucket's check comes first (§4.7)
            val both = client.uploadFile(
                path,
                missing,
                S3UploadFileOptions {
                    bucket = S3Bucket.fromOutputs("missing")
                    progressStallTimeout = S3StallTimeout.Interval(Duration.ZERO)
                }
            )
            both.state shouldBe S3TransferState.FAILED
            both.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "No bucket named \"missing\" is in AmplifyS3ClientConfiguration.buckets."

            // And: nothing reached a coordinator
            engine.runtime.registry.all.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
        }

    @Test
    fun `the checks after the call run in order, the local path, the file, the headers, the size, then the path`() =
        engineTest(inspector = oversized("over.bin")) { engine ->
            // Given: a client whose threshold is 100 bytes and whose identity ID provider counts its calls, a bad
            // metadata name, and an empty path
            val asked = AtomicInteger()
            val client = engine.client(
                AmplifyS3ClientOptions {
                    multipartUploadThreshold = 100
                    identityIdProvider = IdentityIdProvider { "us-east-1:${asked.incrementAndGet()}" }
                }
            )
            val badHeader = S3UploadFileOptions { metadata = mapOf("camera model" to "X100") }
            val empty = S3Path.fromString("")
            val identity = S3Path.fromIdentityId { "private/$it/photo.jpg" }

            // When: each upload is wrong at one step and at every step after it
            val relative = client.uploadFile(empty, File("photo.jpg"), badHeader).result()
            val missing = client.uploadFile(empty, File(folder.root, "missing.jpg"), badHeader).result()
            val header = client.uploadFile(identity, file(500, "large.bin"), badHeader).result()
            val large = client.uploadFile(empty, file(101, "over.bin")).result()
            val pathless = client.uploadFile(empty, file(100, "small.bin")).result()

            // Then: each fails at its first wrong step, the identity ID provider never asked, nothing sent or saved
            relative.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "The file to upload has a relative path."
            missing.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The file to upload is missing."
            header.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "A metadata name has the character U+0020, which a header name can't hold, and metadata is sent as " +
                "headers."
            large.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "The file is too large to upload: a multipart upload holds at most 10,000 parts of 5 GiB."
            pathless.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "The path is empty."
            asked.get() shouldBe 0
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }

    @Test
    fun `a missing file, a directory, a FIFO and an unreadable file fail with localFile, asking and sending nothing`() =
        engineTest { engine ->
            // Given: a client whose identity ID provider counts its calls, and, where the system can make them, a
            // named pipe nothing writes to and a file the user can't read
            val asked = AtomicInteger()
            val client = engine.client(
                AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { "id-${asked.incrementAndGet()}" } }
            )
            val identity = S3Path.fromIdentityId { "private/$it/photo.jpg" }
            val cases = mutableListOf(
                File(folder.root, "missing.jpg") to "The file to upload is missing.",
                folder.newFolder("photos") to "The file to upload is a directory, which can't be uploaded."
            )
            val pipe = File(folder.root, "pipe")
            runCatching { ProcessBuilder("mkfifo", pipe.path).start().waitFor(10, TimeUnit.SECONDS) }
            if (pipe.exists()) cases += pipe to "The file to upload is not a regular file."
            val locked = file(10, "locked.bin").apply { setReadable(false, false) }
            // Root, as on some CI runners, reads every file.
            if (!locked.canRead()) cases += locked to "The file to upload could not be read."

            cases.forEach { (local, text) ->
                withClue(text) {
                    // When: a FIFO would block an open forever, so a result shows nothing opened it
                    val error = client.uploadFile(identity, local).result().shouldBeFailure().error

                    // Then
                    error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
                    error.message shouldBe text
                    listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
                        it shouldNotContain folder.root.path
                    }
                }
            }
            asked.get() shouldBe 0
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }

    @Test
    fun `a FIFO made with mkfifo is refused without blocking`() = engineTest { engine ->
        // Given: a named pipe that nothing writes to, whose open would block forever
        val pipe = File(folder.root, "fifo")
        val made = runCatching { ProcessBuilder("mkfifo", pipe.path).start().waitFor(10, TimeUnit.SECONDS) }
        assumeTrue("This system can't make a named pipe.", made.getOrNull() == true && pipe.exists())
        val client = engine.client()

        // When
        val result = client.uploadFile(path, pipe).result()

        // Then: refused as not a regular file, so nothing opened it; an open would block runTest's own thread, the
        // harness's blocking-I/O lane, which runTest's timeout can't unwind, until the class's 60 s timeout
        result.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
            "The file to upload is not a regular file."
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `an identity path is resolved once across attempts`() = engineTest(random = fixedRandom(0.5)) { engine ->
        // Given: a client whose identity ID provider counts its calls, and a PutObject that fails once with a 503
        val asked = AtomicInteger()
        val client = engine.client(
            AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { "id-${asked.incrementAndGet()}" } }
        )
        engine.transport.script(PUT, throwing(s3Failure(503)), putSucceeds())

        // When
        val item = client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, file(10))
            .result().shouldBeSuccess().data.item

        // Then: one call, whose ID both attempts' keys and the value hold
        asked.get() shouldBe 1
        engine.transport.calls.map { it.put.target.key } shouldBe List(2) { "private/id-1/photo.jpg" }
        item.path shouldBe "private/id-1/photo.jpg"
    }

    // MARK: Retries and a changed file

    @Test
    fun `S3's refusal fails at once, and a transient failure is retried after its backoff`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a client, and PutObjects that get a 403, then a 503 and a success
            engine.transport.script(
                PUT,
                throwing(s3Failure(403, "AccessDenied")),
                throwing(s3Failure(503)),
                putSucceeds()
            )
            val client = engine.client()

            // When
            val denied = client.uploadFile(path, file(10, "denied.bin")).result()
            val retried = client.uploadFile(path, file(10, "retried.bin"))
            runCurrent()
            val retryCalls = engine.transport.calls.size
            advanceTimeBy(250)
            runCurrent()

            // Then: the 403 fails after one attempt with access denied, S3's status and code; the 503 is sent again
            // after half of its 0.5 s bound, and completes
            denied.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>().run {
                statusCode shouldBe 403
                s3ErrorCode shouldBe "AccessDenied"
            }
            retryCalls shouldBe 2
            engine.transport.calls.size shouldBe 3
            retried.result().shouldBeSuccess()
        }

    @Test
    fun `a file changed before a resume or a retry fails with localFile, sending nothing more`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: two uploads: one whose PutObject waits, one whose PutObject fails with a 503
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), throwing(s3Failure(503)))
            val client = engine.client()
            val pausedFile = file(100, "paused.bin")
            val retriedFile = file(100, "retried.bin")
            val paused = client.uploadFile(path, pausedFile)
            runCurrent()
            val retried = client.uploadFile(path, retriedFile)
            runCurrent()

            // When: the first is paused, its file rewritten with other bytes of the same size and a later date, and
            // resumed; the second's file is cut to 50 bytes in its backoff
            paused.pause()
            runCurrent()
            pausedFile.writeBytes(ByteArray(100) { 7 })
            pausedFile.setLastModified(pausedFile.lastModified() + 10_000)
            paused.resume()
            retriedFile.writeBytes(ByteArray(50))
            advanceTimeBy(250)
            runCurrent()

            // Then: both fail with localFile, and no third PutObject was sent
            listOf(paused, retried).forEach { operation ->
                operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
                    .message shouldBe "The file to upload changed after the upload started."
            }
            engine.transport.calls.size shouldBe 2
        }

    @Test
    fun `whether the file is still the one inspected is the engine inspector's verdict, not a field comparison`() =
        engineTest(inspector = verdicts) { engine ->
            // Given: an inspector that inspects as the JVM's does and answers its rule as the test says, and uploads
            // whose first PutObject waits
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                putSucceeds(),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val client = engine.client()
            val rewritten = file(100, "rewritten.bin")
            val untouched = file(100, "untouched.bin")

            // When: one is paused, its file rewritten with other bytes and a later date, and resumed, while the rule
            // says it is the same file
            val same = client.uploadFile(path, rewritten)
            runCurrent()
            same.pause()
            runCurrent()
            rewritten.writeBytes(ByteArray(100) { 7 })
            rewritten.setLastModified(rewritten.lastModified() + 10_000)
            same.resume()
            val sameResult = same.result()
            val sameInspected = verdicts.inspected.toList()
            val sameAsked = verdicts.asked.toList()

            // And: the other is paused and resumed with its file untouched, while the rule says it isn't the same file
            verdicts.inspected.clear()
            verdicts.asked.clear()
            verdicts.same = false
            val other = client.uploadFile(path, untouched)
            runCurrent()
            other.pause()
            runCurrent()
            other.resume()
            val otherResult = other.result()

            // Then: the first, whose fields changed, completed with a second PutObject; the rule was asked with the
            // identity first inspected, the one found before the second attempt, and the file
            sameResult.shouldBeSuccess()
            sameInspected.size shouldBe 2
            sameInspected[0] shouldNotBe sameInspected[1]
            sameAsked shouldBe listOf(Triple(sameInspected[0], sameInspected[1], rewritten))

            // And: the second, whose fields didn't change, failed with localFile before another PutObject
            otherResult.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The file to upload changed after the upload started."
            verdicts.inspected.size shouldBe 2
            verdicts.inspected[0] shouldBe verdicts.inspected[1]
            verdicts.asked shouldBe listOf(Triple(verdicts.inspected[0], verdicts.inspected[1], untouched))
            engine.transport.calls.size shouldBe 3
        }

    // MARK: Pause, resume and cancel

    @Test
    fun `a pause after the PutObject's 2xx lets the upload complete with it`() = engineTest { engine ->
        // Given: an upload whose PutObject goes on past a cancel, as one S3 already answered would
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(PUT, {
            withContext(NonCancellable) { answered.await() }
            PutOutcome("\"etag-1\"", "version-1")
        })
        val client = engine.client()
        val operation = client.uploadFile(path, file(100))
        runCurrent()

        // When: it is paused, then the 2xx comes
        operation.pause()
        runCurrent()
        val paused = operation.snapshot()
        answered.complete(Unit)

        // Then: it showed paused, then completed with the late 2xx (T7)
        paused.state shouldBe S3TransferState.PAUSED
        operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
        operation.snapshot() shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
    }

    @Test
    fun `a pause and a resume after the PutObject finished still complete with it, cancelling the next attempt`() =
        engineTest { engine ->
            // Given: an upload whose first PutObject goes on past a cancel, and whose second waits
            val answered = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                {
                    withContext(NonCancellable) { answered.await() }
                    PutOutcome("\"etag-1\"", "version-1")
                },
                waitsFor(CompletableDeferred(), returning(PutOutcome("\"etag-2\"", "version-2")))
            )
            val client = engine.client()
            val operation = client.uploadFile(path, file(100))
            runCurrent()

            // When: it is paused and resumed, so attempt 2 runs, and then attempt 1's 2xx comes
            operation.pause()
            runCurrent()
            operation.resume()
            runCurrent()
            val calls = engine.transport.calls.size
            answered.complete(Unit)

            // Then: the upload completes with attempt 1's object, and attempt 2's PutObject was cancelled
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
            calls shouldBe 2
            engine.transport.calls[1].cancelled.shouldBeTrue()
        }

    @Test
    fun `a resume sends the whole file again, and progress stays until the new attempt passes it`() =
        engineTest { engine ->
            // Given: an upload whose first PutObject sends 40 bytes and waits, and whose second sends 10, 60, then
            // all 100 and succeeds
            val second = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())),
                moves(10, then = waitsFor(second, moves(60, 100, then = putSucceeds())))
            )
            val client = engine.client()
            val local = file(100)
            val operation = client.uploadFile(path, local)
            runCurrent()

            // When: it is paused and resumed
            operation.pause()
            runCurrent()
            val paused = operation.snapshot()
            operation.resume()
            runCurrent()
            val resumed = operation.snapshot()
            second.complete(Unit)

            // Then: the pause showed 40 bytes, and the resume's 10 left it at 40 (T9); the second PutObject sent the
            // whole file again, and the upload completed
            paused shouldBe S3TransferProgress(40, 100, S3TransferState.PAUSED)
            resumed shouldBe S3TransferProgress(40, 100, S3TransferState.IN_PROGRESS)
            operation.result().shouldBeSuccess()
            engine.transport.calls.map { listOf(it.region.file, it.region.start, it.region.endInclusive) } shouldBe
                List(2) { listOf(local, 0L, 99L) }
            engine.transport.calls.first().cancelled.shouldBeTrue()
        }

    @Test
    fun `progress counts the bytes sent out of the file's size`() = engineTest { engine ->
        // Given: an upload of 1,000 bytes whose PutObject sends 400, waits, then sends the rest
        val rest = CompletableDeferred<Unit>()
        engine.transport.script(PUT, moves(400, then = waitsFor(rest, moves(1_000, then = putSucceeds()))))
        val client = engine.client()

        // When
        val operation = client.uploadFile(path, file(1_000))
        val before = operation.snapshot()
        runCurrent()
        val sending = operation.snapshot()
        rest.complete(Unit)
        operation.result().shouldBeSuccess()

        // Then: 0 with no total yet, then 400 of 1,000 in progress, then all of it, completed
        before shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
        sending shouldBe S3TransferProgress(400, 1_000, S3TransferState.IN_PROGRESS)
        operation.snapshot() shouldBe S3TransferProgress(1_000, 1_000, S3TransferState.COMPLETED)
    }

    @Test
    fun `cancel gives cancelled, a cancelled final snapshot, and cancels the PutObject`() = engineTest { engine ->
        // Given: an upload whose PutObject has sent 40 of 100 bytes and waits
        engine.transport.script(PUT, moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())))
        val client = engine.client()
        val operation = client.uploadFile(path, file(100))
        runCurrent()

        // When
        operation.cancel()

        // Then
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>().run {
            message shouldBe "The upload was cancelled."
            recoverySuggestion shouldBe "Start the upload again."
        }
        operation.snapshot() shouldBe S3TransferProgress(40, 100, S3TransferState.CANCELLED)
        engine.transport.calls.single().cancelled.shouldBeTrue()
    }

    // MARK: The watchdog

    @Test
    fun `the watchdog runs only while a request runs, so a paused upload doesn't stall and its resume is watched`() =
        engineTest { engine ->
            // Given: an upload with a 60 s stall timeout whose PutObjects never answer
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val client = engine.client()
            val operation = client.uploadFile(path, file(100), S3UploadFileOptions { progressStallTimeout = sixty })
            runCurrent()

            // When: it is paused at 10 s, and resumed at 200 s
            advanceTo(10.0)
            operation.pause()
            runCurrent()
            advanceTo(200.0)
            val paused = operation.snapshot()
            operation.resume()
            runCurrent()
            advanceTo(259.0)
            val beforeStall = operation.snapshot().state
            advanceTo(260.0)

            // Then: it was still paused at 200 s, and its new attempt, watched from 200 s, stalled at 260 s with the
            // transfer error naming the timeout, its PutObject cancelled
            paused.state shouldBe S3TransferState.PAUSED
            beforeStall shouldBe S3TransferState.IN_PROGRESS
            operation.state shouldBe S3TransferState.FAILED
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>().run {
                message shouldBe "The upload made no progress for 60 seconds, so it was stopped."
                recoverySuggestion shouldBe "Check the network connection, then upload again. progressStallTimeout " +
                    "sets how long an upload may go without progress."
                cause shouldBe null
            }
            engine.transport.calls.map { it.cancelled } shouldBe listOf(true, true)
        }

    @Test
    fun `an upload waiting for S3's response doesn't stall`() = engineTest { engine ->
        // Given: a client with a 60 s stall timeout, and an upload of a 10-byte file whose PutObject runs from 0 s,
        // counts all 10 bytes at 5 s, then waits for S3's answer
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(PUT, {
            delay(5_000)
            checkNotNull(counter).add(10)
            answered.await()
            PutOutcome("\"etag-1\"", null)
        })
        val client = engine.client(AmplifyS3ClientOptions { progressStallTimeout = sixty })
        val operation = client.uploadFile(path, file(10))
        runCurrent()

        // When: the clock reaches 50 s, where the wake armed at the start finds nothing due, then 200 s
        advanceTo(50.0)
        val ticked = engine.runtime.registry.coordinator(bucketScope).snapshot()
        advanceTo(200.0)
        val waiting = operation.state

        // Then: no wake is armed after the tick, and the upload still runs at 200 s, unwatched while the engine's
        // socket timeouts bound the wait for S3's answer; S3's 2xx then completes it
        ticked.ticks shouldBe 1
        ticked.wakeDeadline shouldBe null
        waiting shouldBe S3TransferState.IN_PROGRESS
        answered.complete(Unit)
        operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
    }

    @Test
    fun `a stalled upload isn't retried, and a wait for a slot or a backoff doesn't stall`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a client with a 20 s stall timeout; four uploads whose PutObjects never answer, which hold the
            // scope's four slots, and a fifth, whose PutObject S3 throttles seven times, backing off 25.75 s in all,
            // then takes
            val twenty = AmplifyS3ClientOptions { progressStallTimeout = S3StallTimeout.Interval(20.seconds) }
            val client = engine.client(twenty)
            engine.transport.script(
                PUT,
                *Array(4) { waitsFor(CompletableDeferred(), putSucceeds()) },
                *Array(7) { throwing(s3Failure(503, "SlowDown")) },
                putSucceeds()
            )
            val stalled = (1..4).map { client.uploadFile(path, file(10, "stalled-$it.bin")) }
            runCurrent()
            val throttled = client.uploadFile(path, file(10, "throttled.bin"))
            runCurrent()

            // When: the clock reaches 19 s, then the uploads run to their end
            advanceTo(19.0)
            val waiting = throttled.snapshot().state
            val sent = engine.transport.calls.size

            // Then: at 19 s the fifth waits for its slot, unsent; at 20 s the four stall, each after one PutObject,
            // and the fifth, unwatched while it waited 20 s for a slot and while it backed off, completes
            waiting shouldBe S3TransferState.WAITING
            sent shouldBe 4
            stalled.forEach { it.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>() }
            throttled.result().shouldBeSuccess()
            engine.transport.calls.size shouldBe 12
        }

    @Test
    fun `the upload's stall timeout wins over the client's, and Disabled turns it off`() = engineTest { engine ->
        // Given: a client with a 60 s stall timeout, an upload of its own 20 s, and one with Disabled, whose
        // PutObjects never answer
        engine.transport.script(PUT, *Array(2) { waitsFor(CompletableDeferred(), putSucceeds()) })
        val client = engine.client(AmplifyS3ClientOptions { progressStallTimeout = sixty })
        val own = client.uploadFile(
            path,
            file(10, "own.bin"),
            S3UploadFileOptions {
                progressStallTimeout = S3StallTimeout.Interval(20.seconds)
            }
        )
        val disabled = client.uploadFile(
            path,
            file(10, "disabled.bin"),
            S3UploadFileOptions {
                progressStallTimeout = S3StallTimeout.Disabled
            }
        )
        runCurrent()

        // When
        advanceTo(20.0)
        val ownState = own.state
        advanceTo(600.0)

        // Then: the first stalled at 20 s, naming 20 seconds; the second still runs at 600 s
        ownState shouldBe S3TransferState.FAILED
        own.result().shouldBeFailure().error.message shouldBe
            "The upload made no progress for 20 seconds, so it was stopped."
        disabled.state shouldBe S3TransferState.IN_PROGRESS
        disabled.cancel()
        disabled.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
    }

    @Test
    fun `a slow 1 MiB PUT with a stall timeout doesn't stall falsely`() = engineTest { engine ->
        // Given: a client with a 30 s stall timeout, and two 1 MiB uploads at 20 KiB/s, 51.2 s each: the first's body
        // sent slowly, each chunk re-arming the watchdog; the second's first pass cut at 768 KiB, then resent slowly
        // from its first byte, as OkHttp resends a replayable body on a stale pooled connection, so its count stands
        // at 768 KiB, below the payload, until the resend passes it at 41.6 s, longer than the timeout, each report
        // re-arming the watchdog through the coordinator (gate 6.1)
        val mib = 1_048_576L
        val chunk = 65_536L
        val slow: suspend FakeTransport.Call.() -> Unit = {
            repeat((mib / chunk).toInt()) {
                delay(3_200)
                checkNotNull(counter).add(chunk)
            }
        }
        engine.transport.script(
            PUT,
            {
                slow()
                PutOutcome("\"slow\"", null)
            },
            {
                checkNotNull(counter).add(mib * 3 / 4)
                checkNotNull(counter).startPass()
                slow()
                PutOutcome("\"resent\"", null)
            }
        )
        val thirty = AmplifyS3ClientOptions { progressStallTimeout = S3StallTimeout.Interval(30.seconds) }
        val client = engine.client(thirty)
        val sparse = { name: String ->
            File(folder.root, name).also { RandomAccessFile(it, "rw").use { file -> file.setLength(mib) } }
        }

        // When
        val first = client.uploadFile(path, sparse("slow.bin"))
        val second = client.uploadFile(path, sparse("resent.bin"))

        // Then: both complete, 51.2 s after they began, never stalled
        first.result().shouldBeSuccess().data.item.eTag shouldBe "\"slow\""
        second.result().shouldBeSuccess().data.item.eTag shouldBe "\"resent\""
        currentTime shouldBe 51_200
    }

    // MARK: The run gate (gate 0c)

    @Test
    fun `a block a second before a quiet upload's window ends holds its watchdog, so the cut, not a stall, ends it`() =
        engineTest(gate = { underHold }, inspector = verdicts, random = fixedRandom(0.5)) { engine ->
            // Given: a background upload under a hold run, with a 20 s stall timeout, whose PutObject moves no byte, so
            // its watchdog's window, open from 10 s, ends at 20 s
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds("\"fresh\""))
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val options = S3UploadFileOptions { progressStallTimeout = twenty }
            val operation = engine.client().uploadFile(path, file(100), options)
            runCurrent()

            // When: at 19 s Data Saver blocks the network, and WorkManager stops the hold run 6 ms later, as on the 34
            // image (spike S6)
            advanceTo(19.0)
            coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTo(19.006)
            coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

            // Then: the closed gate held the watchdog, so the window's end at 20 s, which would fail the upload with
            // the stall error, stalled nothing
            advanceTo(20.999)
            operation.state shouldBe S3TransferState.IN_PROGRESS
            engine.transport.calls.single().cancelled.shouldBeFalse()

            // When: the block reaches 2 s
            advanceTo(21.0)

            // Then: the cut stopped the PutObject, uncounted, and the upload inspected its file again at once; it waits
            // for the gate, sending nothing for a minute
            engine.transport.calls.single().cancelled.shouldBeTrue()
            operation.state shouldBe S3TransferState.WAITING
            verdicts.inspected shouldHaveSize 2
            advanceTo(81.0)
            engine.transport.calls shouldHaveSize 1

            // When: Data Saver is turned off, and the hold run starts again
            coordinator.network(usable.copy(epoch = 1))
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))

            // Then: a fresh PutObject completed the upload
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"fresh\""
            engine.transport.calls shouldHaveSize 2
        }

    @Test
    fun `a dead connection after a thaw stalls as an uncounted interruption, and the upload sends its file again`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload of a 100-byte file with a 20 s stall timeout, whose PutObject sends 10 bytes at
            // 1 s
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds("\"fresh\""))
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val options = S3UploadFileOptions { progressStallTimeout = twenty }
            val operation = engine.client().uploadFile(path, file(100), options)
            runCurrent()
            val counter = checkNotNull(engine.transport.calls.single().counter)
            advanceTo(1.0)
            counter.add(10)
            runCurrent()

            // When: at 2 s the app goes HOME with no hold run, which closes the gate but, on Android 14, blocks no
            // network, so the PutObject runs on; it sends 10 more bytes at 5 s, and the process is frozen until 100 s
            advanceTo(2.0)
            coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTo(5.0)
            counter.add(10)
            advanceTo(100.0)

            // Then: though nothing moved for 95 s, nothing stalled behind the closed gate, which held the watchdog
            engine.transport.calls.single().cancelled.shouldBeFalse()
            operation.state shouldBe S3TransferState.IN_PROGRESS

            // When: at the thaw the PutObject pushes 50 bytes, still below the payload, into a connection that died
            // meanwhile, and 16 ms later a hold run attaches, which opens the gate; then nothing more moves, as in
            // s6-api34-datasaver-plan's fourth stall
            counter.add(50)
            runCurrent()
            advanceTo(100.016)
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            runCurrent()

            // Then: the reopening armed a full interval, so nothing stalls before 120.016 s
            advanceTo(120.015)
            operation.state shouldBe S3TransferState.IN_PROGRESS

            // When: that interval passes with the gate open
            advanceTo(120.016)

            // Then: the stall, of an attempt the gate had closed on, was an uncounted interruption, not the stall
            // error: its PutObject was cancelled, and the upload waits out an uncounted backoff
            engine.transport.calls.single().cancelled.shouldBeTrue()
            operation.state shouldBe S3TransferState.WAITING

            // And: once that backoff's 0.375 s are over, not a counted one's 0.25 s, the file is inspected again and a
            // fresh PutObject completes the upload
            advanceTo(120.390)
            engine.transport.calls shouldHaveSize 1
            advanceTo(120.391)
            engine.transport.calls shouldHaveSize 2
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"fresh\""
        }

    @Test
    fun `a body sent before the gate closes leaves the wait for S3's answer unwatched, through the reopening too`() =
        engineTest { engine ->
            // Given: a visible upload of a 100-byte file with a 20 s stall timeout, whose PutObject sends its whole
            // body at once, then waits for S3's answer
            val answer = CompletableDeferred<Unit>()
            engine.transport.script(PUT, moves(100, then = waitsFor(answer, putSucceeds("\"etag-1\""))))
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val options = S3UploadFileOptions { progressStallTimeout = twenty }
            val operation = engine.client().uploadFile(path, file(100), options)
            runCurrent()

            // When: the app goes HOME at 2 s with no hold run, which closes the gate, and a hold run attaches at 30 s,
            // which opens it again; the clock then reaches 200 s
            advanceTo(2.0)
            coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTo(30.0)
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
            advanceTo(200.0)

            // Then: the watchdog, disarmed at the payload, stayed so through both changes: nothing stalled and no wake
            // is armed, as the engine's socket timeouts bound the wait for S3's answer (§5.19); its 2xx completes it
            operation.state shouldBe S3TransferState.IN_PROGRESS
            coordinator.snapshot().wakeDeadline shouldBe null
            engine.transport.calls.single().cancelled.shouldBeFalse()
            answer.complete(Unit)
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
        }

    // MARK: The hold (PR 20)

    @Test
    fun `an upload waits for WorkManager's probe, then a hold run keeps it sending while the app is hidden`() =
        engineTest(
            // The app is known to be hidden, so only an attached hold run opens the gate (§5.8)
            gate = {
                RunGate(
                    GrantState(visible = false, holdAttached = false, epoch = 0),
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)
                )
            },
            inspector = verdicts,
            holds = true
        ) { engine ->
            // Given: a client, WorkManager's probe held, and a PutObject that sends 40 bytes, then waits for S3
            val fake = checkNotNull(engine.holds)
            val probe = CompletableDeferred<Unit>()
            fake.probeGate = probe
            val answer = CompletableDeferred<Unit>()
            engine.transport.script(PUT, moves(40, then = waitsFor(answer, putSucceeds())))
            val client = engine.client()
            val coordinator = engine.runtime.registry.coordinator(bucketScope)

            // When: it uploads while the probe is out
            val operation = client.uploadFile(path, file(100))
            runCurrent()

            // Then: persisted, it waits for WorkManager's answer before its machine starts, so nothing was inspected,
            // saved, asked of WorkManager or sent (D53)
            coordinator.snapshot().awaitingWorkManager shouldBe listOf(TransferId(operation.transferId))
            operation.state shouldBe S3TransferState.WAITING
            verdicts.inspected.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            fake.queries.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()

            // When: WorkManager is found
            fake.probeGate = null
            probe.complete(Unit)
            runCurrent()

            // Then: it started, inspected its file and saved its first record; it counts for the hold, which rose at
            // once: one query of its scope, then one expedited REPLACE; its PutObject waits for the gate
            verdicts.inspected shouldHaveSize 1
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 waiting")
            coordinator.snapshot().holdRunnable shouldBe 1
            fake.queries shouldBe listOf(bucketScope)
            fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            engine.transport.calls.shouldBeEmpty()
            operation.state shouldBe S3TransferState.WAITING

            // When: WorkManager runs the work, whose run attaches, and the grant hears it, the app still hidden
            val run = fake.start(bucketScope)
            runCurrent()
            coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 0))
            runCurrent()

            // Then: its PutObject runs, and the run is held while it does, past the hold's 5 s debounce
            engine.transport.calls shouldHaveSize 1
            operation.state shouldBe S3TransferState.IN_PROGRESS
            advanceTimeBy(10_000)
            runCurrent()
            coordinator.snapshot().hold.run {
                runs.map { it.id } shouldBe listOf(run)
                finishing.shouldBeEmpty()
            }
            fake.runningIds shouldBe setOf(run)

            // When: S3 answers, and 5 s pass
            answer.complete(Unit)
            operation.result().shouldBeSuccess()
            advanceTimeBy(5_000)
            runCurrent()

            // Then: nothing was runnable for 5 s, so the run was let go idle and its work succeeded, nothing more asked
            fake.work.infos(bucketScope).map { it.state } shouldBe listOf(WorkInfo.State.SUCCEEDED)
            coordinator.snapshot().hold.run {
                wanted shouldBe false
                runs.shouldBeEmpty()
            }
            fake.queries shouldHaveSize 1
            fake.enqueues shouldHaveSize 1
        }

    @Test
    fun `a stop of the hold run saves nothing for an upload, whose PutObject runs on to its 2xx`() =
        engineTest(holds = true) { engine ->
            // Given: an upload whose PutObject sends 40 bytes, then waits for S3, and the hold run started for it
            val fake = checkNotNull(engine.holds)
            val answer = CompletableDeferred<Unit>()
            engine.transport.script(PUT, moves(40, then = waitsFor(answer, putSucceeds())))
            val operation = engine.client().uploadFile(path, file(100))
            runCurrent()
            val run = fake.start(bucketScope)
            runCurrent()
            val written = engine.store.writes

            // When: WorkManager stops the run, and S3 then answers
            fake.stop(run)
            runCurrent()
            val atTheStop = engine.store.writes
            answer.complete(Unit)
            val result = operation.result()

            // Then: the stop wrote nothing and cancelled nothing, since a single PutObject has nothing to checkpoint
            // (§5.9): the PutObject ran on, and its 2xx completed the upload
            written shouldBe listOf("upsert ${operation.transferId} 1 waiting")
            atTheStop shouldBe written
            engine.transport.calls.single().cancelled.shouldBeFalse()
            result.shouldBeSuccess().data.item.size shouldBe 100
        }

    @Test
    fun `an upload paused before its key is known isn't runnable, so the hold falls, and its resume raises it again`() =
        engineTest(holds = true) { engine ->
            // Given: a client whose identity ID provider waits, and an upload of an identity path, which counts for the
            // hold while it waits for its key
            val fake = checkNotNull(engine.holds)
            val asked = CompletableDeferred<Unit>()
            val identityId = CompletableDeferred<String>()
            val client = engine.client(
                AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        asked.complete(Unit)
                        identityId.await()
                    }
                }
            )
            engine.transport.script(PUT, putSucceeds())
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val operation = client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, file(100))
            asked.await()
            runCurrent()
            coordinator.snapshot().holdRunnable shouldBe 1
            coordinator.snapshot().hold.wanted shouldBe true

            // When: it is paused while its key resolves
            operation.pause()
            runCurrent()

            // Then: paused before its key, it is runnable no more, and nothing was saved
            operation.state shouldBe S3TransferState.PAUSED
            coordinator.snapshot().holdRunnable shouldBe 0
            engine.store.writes.shouldBeEmpty()

            // When: 4.9 s pass, then 0.1 s more, its key still unresolved
            advanceTimeBy(4_900)
            runCurrent()
            val wantedBefore = coordinator.snapshot().hold.wanted
            advanceTimeBy(100)
            runCurrent()

            // Then: the hold fell 5 s after the pause, its debounce
            wantedBefore shouldBe true
            coordinator.snapshot().hold.wanted shouldBe false

            // When: the key comes
            identityId.complete("us-east-1:abcd")
            runCurrent()

            // Then: its record was saved paused, it is still not runnable, and nothing was sent
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 paused")
            coordinator.snapshot().holdRunnable shouldBe 0
            engine.transport.calls.shouldBeEmpty()

            // When: it is resumed
            operation.resume()
            runCurrent()

            // Then: runnable again, it raised the hold, whose query found the work still due, so nothing more was
            // enqueued; and it completed
            coordinator.snapshot().hold.wanted shouldBe true
            fake.queries shouldHaveSize 2
            fake.enqueues shouldHaveSize 1
            operation.result().shouldBeSuccess()
        }

    private companion object {
        const val KEY = "public/photo.jpg"
    }
}
