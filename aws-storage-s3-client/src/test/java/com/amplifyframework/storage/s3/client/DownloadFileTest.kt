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

import android.system.ErrnoException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.resubmitDownload
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * downloadFile through the client, as Swift's DownloadFileTests test it, on the engine harness's runtime: a fake
 * transport, virtual time and the JVM's file seam over temporary directories, behind a real AmplifyS3Client. The file
 * it writes and its item, a range, acceleration, another bucket, the local file's checks before any request and at the
 * move, its check order, an empty object, the free space, and a released operation; and, on the engine harness alone,
 * a partial its folder refuses and a rebuilt download whose partial the app may no longer open, at an attempt or at the
 * move's fsync, an empty object's too, and one reattach rebuilds from the store (spike S13), their opens failing with
 * the platform's `ErrnoException`. Building the client reads `android.os.Build`, hence Robolectric.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadFileTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val defaultScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)

    // A client whose transfers run on [engine]'s runtime, so on its fake transport, files and virtual time.
    private fun EngineHarness.client(
        configuration: AmplifyS3ClientConfiguration = testConfiguration,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()
    ) = testClient(configuration = configuration, options = options, runtime = runtime)

    // The names in [directory], sorted.
    private fun File.names(): List<String> = list().orEmpty().sorted()

    @Test
    fun `a download writes the object into the local file, its item from the response, and leaves no partial`() =
        engineTest { engine ->
            // Given: a client, an empty directory, and S3's 200 for public/video.mp4 with the headers it sends
            val client = engine.client()
            val directory = folder.newFolder("downloads")
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            val response = wholeObject(
                size = 1_000,
                versionId = "version-1",
                lastModifiedMs = Instant.parse("2026-10-21T07:28:00Z").toEpochMilliseconds(),
                contentType = "video/mp4",
                metadata = mapOf("camera" to "X100")
            )
            engine.transport.script(GET, serves(response, bytes))

            // When
            val operation = client.downloadFile(S3Path.fromString("public/video.mp4"), local)
            val result = operation.result().shouldBeSuccess().data

            // Then: one GetObject of the key in the default bucket, with no range or If-Match; the local file holds the
            // bytes, and nothing else is in its directory; the result names the local file, and the item has the key,
            // the size, the date, the ETag with its quotes, the content type, the metadata and the version ID; the
            // local file was checked, then the partial renamed onto it; 1,000 of 1,000 bytes, completed
            val get = engine.transport.gets.single()
            get.target shouldBe ObjectTarget(defaultScope, "public/video.mp4", accelerate = false)
            get.range.shouldBeNull()
            get.ifMatch.shouldBeNull()
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            directory.names() shouldBe listOf("video.mp4")
            result shouldBe S3DownloadResult(
                S3Item(
                    path = "public/video.mp4",
                    size = 1_000,
                    lastModified = Instant.parse("2026-10-21T07:28:00Z"),
                    eTag = ETAG_1,
                    contentType = "video/mp4",
                    metadata = mapOf("camera" to "X100"),
                    versionId = "version-1"
                ),
                local
            )
            engine.files.checked shouldContainExactly listOf(local)
            engine.files.moves.single().second shouldBe local
            engine.files.moves.single().first.parentFile shouldBe directory
            operation.collectLast() shouldBe S3TransferProgress(1_000, 1_000, COMPLETED)
        }

    @Test
    fun `a ranged download writes the range's bytes, its item the whole object's size`() = engineTest { engine ->
        // Given: S3's 206 for bytes 100 to 199 of a 5,000-byte object
        val client = engine.client()
        val local = File(folder.newFolder(), "part.bin")
        val bytes = objectBytes(100)
        engine.transport.script(GET, serves(partialObject(100, 199, 5_000), bytes))

        // When
        val operation = client.downloadFile(
            S3Path.fromString("public/video.mp4"),
            local,
            S3DownloadFileOptions { bytesRange = S3ByteRange.Closed(100, 199) }
        )
        val result = operation.result().shouldBeSuccess().data

        // Then: the range was asked for; the file holds its 100 bytes, and the item has the whole object's size
        engine.transport.gets.single().range shouldBe S3ByteRange.Closed(100, 199)
        local.readBytes().contentEquals(bytes).shouldBeTrue()
        result.item.size shouldBe 5_000
        operation.collectLast() shouldBe S3TransferProgress(100, 100, COMPLETED)
    }

    @Test
    fun `acceleration comes from the options, else the client, and its records keep it`() = engineTest { engine ->
        // Given: a client without acceleration and one with it, on the same bucket
        val plain = engine.client()
        val accelerated = engine.client(options = AmplifyS3ClientOptions { useAccelerateEndpoint = true })
        val directory = folder.newFolder()
        val downloads = listOf(plain to null, plain to true, accelerated to null, accelerated to false)
        repeat(downloads.size) { engine.transport.script(GET, serves(wholeObject(10), objectBytes(10))) }

        // When: the first downloads with the option unset, then true; the second with it unset, then false; each to a
        // local file of its own, one after the other
        val ids = downloads.mapIndexed { index, (client, accelerate) ->
            val operation = client.downloadFile(
                S3Path.fromString("public/photo.jpg"),
                File(directory, "photo-$index.jpg"),
                S3DownloadFileOptions { useAccelerateEndpoint = accelerate }
            )
            operation.result().shouldBeSuccess()
            operation.transferId
        }

        // Then: unaccelerated, accelerated, accelerated, unaccelerated (D33), each download's records as it ran
        engine.transport.gets.map { it.target.accelerate } shouldBe listOf(false, true, true, false)
        ids.map { id -> engine.store.upserted.filter { it.id.value == id }.map { it.accelerate }.toSet() } shouldBe
            listOf(setOf(false), setOf(true), setOf(true), setOf(false))
    }

    @Test
    fun `a download from another bucket runs on that bucket's coordinator`() = engineTest { engine ->
        // Given: a client whose buckets has "archive", my-archive in ap-south-1
        val client = engine.client(
            configuration = testConfiguration.copy(
                buckets = mapOf("archive" to S3BucketInfo("my-archive", "ap-south-1"))
            )
        )
        val directory = folder.newFolder()
        repeat(2) { engine.transport.script(GET, servesHeld(wholeObject(10), objectBytes(10), before = 5)) }

        // When: it downloads from fromBucketInfo my-other-bucket in us-west-2, and from fromOutputs "archive", as
        // Swift's testTheBucketComesFromTheOptions does, each to a local file of its own
        val other = S3Bucket.fromBucketInfo(S3BucketInfo("my-other-bucket", "us-west-2"))
        val operations = listOf(other, S3Bucket.fromOutputs("archive")).mapIndexed { index, bucket ->
            client.downloadFile(
                S3Path.fromString("public/photo.jpg"),
                File(directory, "photo-$index.jpg"),
                S3DownloadFileOptions { this.bucket = bucket }
            )
        }
        advanceUntilIdle()

        // Then: a GetObject went to each bucket and region, and each transfer is on its own scope's coordinator, of the
        // two built
        val scopes = listOf(ScopeKey.of("my-other-bucket", "us-west-2"), ScopeKey.of("my-archive", "ap-south-1"))
        engine.transport.gets.map { it.target.scope } shouldContainExactlyInAnyOrder scopes
        engine.runtime.registry.all.map { it.scope } shouldBe scopes
        scopes.zip(operations).forEach { (scope, operation) ->
            withClue(scope) {
                engine.runtime.registry.coordinator(scope).snapshot().transfers.map { it.value } shouldBe
                    listOf(operation.transferId)
            }
        }
        operations.forEach { operation ->
            operation.cancel()
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        }
    }

    @Test
    fun `a file at the local file is replaced in one rename, and a directory there is refused before any request`() =
        engineTest { engine ->
            // Given: a local file that holds other bytes, and a local path that is a directory with a file in it
            val client = engine.client()
            val directory = folder.newFolder()
            val existing = File(directory, "video.mp4").apply { writeBytes(ByteArray(50) { 7 }) }
            val inTheWay = File(directory, "photos").apply { mkdir() }
            File(inTheWay, "kept.jpg").writeBytes(ByteArray(5))
            val bytes = objectBytes(300)
            engine.transport.script(GET, serves(wholeObject(300), bytes))

            // When: it downloads into each
            val replaced = client.downloadFile(S3Path.fromString("public/video.mp4"), existing).result()
            val refused = client.downloadFile(S3Path.fromString("public/photos"), inTheWay).result()

            // Then: the file holds the object; the directory fails as the local file's, before any request, and is as
            // it was; only the one GetObject went out
            replaced.shouldBeSuccess()
            existing.readBytes().contentEquals(bytes).shouldBeTrue()
            val error = refused.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The local file is a directory, which a download doesn't replace."
            error.recoverySuggestion shouldBe "Pass the path of a file to write, then start the download again."
            inTheWay.names() shouldBe listOf("kept.jpg")
            engine.transport.gets.size shouldBe 1
            directory.names() shouldBe listOf("photos", "video.mp4")
        }

    @Test
    fun `a missing directory or a file in its place fails as the local file's before any request, making nothing`() =
        engineTest { engine ->
            // Given: a local file in a directory that doesn't exist, and one under a file
            val client = engine.client()
            val root = folder.newFolder()
            val missing = File(root, "missing/video.mp4")
            val aFile = File(root, "notes.txt").apply { writeText("notes") }
            val underAFile = File(aFile, "video.mp4")

            // When
            val errors = listOf(missing, underAFile).map { local ->
                client.downloadFile(S3Path.fromString("public/video.mp4"), local).result().shouldBeFailure().error
            }

            // Then: each is the local file's error with its own text; nothing was sent, and nothing made
            errors[0].shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The local file's directory does not exist."
            errors[0].recoverySuggestion shouldBe
                "Create the directory, or pass a local file in one that exists, then start the download again."
            errors[1].shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The local file's directory is not a directory."
            engine.transport.calls.shouldBeEmpty()
            root.names() shouldBe listOf("notes.txt")
        }

    @Test
    fun `a relative local file or an invalid range fails as validation before the identity ID provider is asked`() =
        engineTest { engine ->
            // Given: a client whose identity ID provider counts its calls
            val calls = AtomicInteger()
            val client = engine.client(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        calls.incrementAndGet()
                        "us-east-1:abcd"
                    }
                }
            )
            val path = S3Path.fromIdentityId { "private/$it/video.mp4" }

            // When: it downloads an identity path to a relative local file, and with a range from -1 to an absolute
            val relative = client.downloadFile(path, File("downloads/video.mp4")).result().shouldBeFailure().error
            val range = client.downloadFile(
                path,
                File(folder.newFolder(), "video.mp4"),
                S3DownloadFileOptions { bytesRange = S3ByteRange.From(-1) }
            ).result().shouldBeFailure().error

            // Then: validation each time, the range's naming its first byte, before the provider and any check
            relative.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "The local file to download to has a relative path."
            range.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "bytesRange starts at byte -1; it must start at byte 0 or later."
            calls.get() shouldBe 0
            engine.files.checked.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
        }

    @Test
    fun `a bucket that is not valid fails the operation at once, with no coordinator`() = engineTest { engine ->
        // Given: a client with no buckets entries
        val client = engine.client()

        // When: it downloads from fromOutputs "photos"
        val operation = client.downloadFile(
            S3Path.fromString("public/video.mp4"),
            File(folder.newFolder(), "video.mp4"),
            S3DownloadFileOptions { bucket = S3Bucket.fromOutputs("photos") }
        )

        // Then: already failed as validation, at 0 bytes; no coordinator was built and nothing was checked or sent
        operation.state shouldBe FAILED
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>()
        engine.runtime.registry.all.shouldBeEmpty()
        engine.files.checked.shouldBeEmpty()
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `an empty object writes an empty file, its partial made before the GetObject is sent`() = engineTest { engine ->
        // Given: S3's 200 for an object with no byte, whose GetObject notes the files in the local file's directory
        // and their sizes as it is sent, and a local file that held some
        val client = engine.client()
        val directory = folder.newFolder()
        val local = File(directory, "empty.txt").apply { writeText("old") }
        var atTheRequest: Map<String, Long>? = null
        val serving = serves(wholeObject(0), ByteArray(0))
        engine.transport.script(GET, {
            atTheRequest = directory.listFiles().orEmpty().associate { it.name to it.length() }
            serving(this)
        })

        // When
        val operation = client.downloadFile(S3Path.fromString("public/empty.txt"), local)
        val result = operation.result().shouldBeSuccess().data

        // Then: the empty partial was there before the request, so a name its folder refuses fails before one (spike
        // S13); the local file is there and empty (V2-D35), its item 0 bytes, and 0 of 0 completed
        val partialName = DownloadDestination.partialName(local, TransferId(operation.transferId))
        atTheRequest shouldBe mapOf(partialName to 0L, "empty.txt" to 3L)
        local.exists().shouldBeTrue()
        local.length() shouldBe 0
        directory.names() shouldBe listOf("empty.txt")
        result.item.size shouldBe 0
        operation.collectLast() shouldBe S3TransferProgress(0, 0, COMPLETED)
    }

    @Test
    fun `a partial file its folder refuses fails as the local file's before any request, leaving nothing`() =
        engineTest { engine ->
            // Given: a download into a local file whose new partial its folder refuses with EPERM, as Pictures does a
            // name that isn't an image's from API 30 (spike S13, 1a)
            val directory = folder.newFolder()
            val local = File(directory, "notes.txt")
            val download = engine.submitDownloadFile(
                local,
                partials = { PartialFileSink(it) { file -> throw refusal(file, EPERM) } }
            )

            // When
            val error = download.operation.result().shouldBeFailure().error
            advanceUntilIdle()

            // Then: the local file's error, once its first record was saved, with no request sent and nothing left;
            // the failure is saved before the result, then deleted once taken
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The local file's folder doesn't accept a file with this name."
            engine.transport.calls.shouldBeEmpty()
            directory.names().shouldBeEmpty()
            val id = download.id.value
            engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 failed", "delete $id")
        }

    @Test
    fun `a rebuilt download whose partial the app may no longer open starts from 0 under its next name, saved first`() =
        engineTest { engine ->
            // Given: a record an earlier process saved pinned at 400 of 1,000 bytes, its partial there but no longer
            // the app's to open, whose open fails with EACCES, as after a device crash in a shared folder (spike S13,
            // 2b); a GetObject that notes the partial names the store holds as it is sent
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            val record = rebuiltRecord(local)
            val old = File(directory, checkNotNull(record.partialName)).apply { writeBytes(bytes.copyOf(400)) }
            engine.store.seed(record)
            var namedAtTheRequest: List<String?>? = null
            val serving = serves(wholeObject(1_000), bytes)
            engine.transport.script(GET, {
                namedAtTheRequest = engine.store.upserted.map { it.partialName }
                serving(this)
            })
            val partials = { file: File ->
                PartialFileSink(file) { if (it == old) throw refusal(it, EACCES) else RandomAccessFile(it, "rw") }
            }

            // When
            val result = engine.resubmitDownload(record, partials = partials).operation.result().shouldBeSuccess().data
            advanceUntilIdle()

            // Then: before the one GetObject, its restart was saved, then a record naming the next partial with no
            // bytes; it asked for the whole object from byte 0 with If-Match, into that partial, moved onto the local
            // file; the old partial was deleted, as it can be here
            val next = DownloadDestination.partialName(local, record.id, 1)
            namedAtTheRequest shouldBe listOf(old.name, next)
            engine.store.writes shouldBe listOf(
                "upsert rebuilt 5 waiting",
                "upsert rebuilt 6 waiting",
                "upsert rebuilt 7 moving",
                "upsert rebuilt 8 completed",
                "delete rebuilt"
            )
            engine.store.upserted.map { it.bytesTransferred } shouldBe listOf(400L, 0L, 1_000L, 1_000L)
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            result.localFile shouldBe local
            directory.names() shouldBe listOf("video.mp4")
        }

    @Test
    fun `a download reattach rebuilds whose partial won't open starts from 0 under its next name, saved first`() {
        // Each run's old partial refuses its open with the run's errno; any other file opens.
        val refused = AtomicReference<Pair<File, Int>?>()
        val partials = { file: File ->
            PartialFileSink(file) { opened ->
                val (old, errno) = refused.get() ?: (null to 0)
                if (opened == old) throw refusal(opened, errno) else RandomAccessFile(opened, "rw")
            }
        }
        listOf(EACCES, EPERM).forEach { errno ->
            engineTest(partialFiles = partials) { engine ->
                // Given: a record an earlier process saved pinned at 400 of 1,000 bytes, its partial there but no
                // longer the app's to open, by EACCES or EPERM, as after a device crash in a shared folder (spike S13,
                // 2b); a client registered for the bucket; a GetObject that notes the partial names the store holds
                // as it is sent, and a store that notes whether the next partial is there as its record is written
                val directory = folder.newFolder()
                val local = File(directory, "video.mp4")
                val bytes = objectBytes(1_000)
                // Written at this launch's start, so cleanup's 7-day rule leaves it.
                val record = rebuiltRecord(local).copy(updatedAtMs = EPOCH_MS)
                val old = File(directory, checkNotNull(record.partialName)).apply { writeBytes(bytes.copyOf(400)) }
                refused.set(old to errno)
                val next = File(directory, DownloadDestination.partialName(local, record.id, 1))
                var nextAtItsRecord: Boolean? = null
                engine.store.failing = { line ->
                    if (line == "upsert rebuilt 6 waiting") nextAtItsRecord = next.exists()
                    false
                }
                engine.store.seed(record)
                engine.runtime.registry.register(engine.context, setOf(defaultScope))
                var namedAtTheRequest: List<String?>? = null
                val serving = serves(wholeObject(1_000), bytes)
                engine.transport.script(GET, {
                    namedAtTheRequest = engine.store.upserted.map { it.partialName }
                    serving(this)
                })

                // When: the bucket warms up, as a client's construction does once PR 31 wires it
                val coordinator = engine.runtime.registry.coordinator(defaultScope)
                coordinator.warmStart()
                advanceUntilIdle()

                // Then: it took the partial as holding nothing: its restart was saved, then a record naming the next
                // partial with no bytes, before that file was made, and before the one GetObject, which asked for the
                // object from the range's first byte with If-Match, into that partial, moved onto the local file; the
                // old partial was deleted, as it can be here, and its result is kept for a list
                withClue("errno $errno") {
                    nextAtItsRecord shouldBe false
                    namedAtTheRequest shouldBe listOf(old.name, next.name)
                    engine.store.writes shouldBe listOf(
                        "upsert rebuilt 5 waiting",
                        "upsert rebuilt 6 waiting",
                        "upsert rebuilt 7 moving",
                        "upsert rebuilt 8 completed"
                    )
                    engine.store.upserted.map { it.partialName to it.bytesTransferred } shouldBe
                        listOf(old.name to 400L, next.name to 0L, next.name to 1_000L, next.name to 1_000L)
                    engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
                    local.readBytes().contentEquals(bytes).shouldBeTrue()
                    directory.names() shouldBe listOf("video.mp4")
                    val kept = coordinator.snapshot().keptResults.getValue(record.id)
                    ((kept as Result.Success).data as TransferValue.Download).result.localFile shouldBe local
                }
            }
        }
    }

    @Test
    fun `a rebuilt download holding every byte whose partial the app may no longer open starts over, not failing`() =
        engineTest { engine ->
            // Given: a record an earlier process saved pinned with all 1,000 bytes checkpointed, its partial there but
            // no longer the app's to open, whose open fails with EACCES, as after a device crash in a shared folder
            // before the moving write (spike S13, 2b), so the move's fsync is the first to open it
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            val record = rebuiltRecord(local).copy(bytesTransferred = 1_000)
            val old = File(directory, checkNotNull(record.partialName)).apply { writeBytes(bytes) }
            engine.store.seed(record)
            engine.transport.script(GET, serves(wholeObject(1_000), bytes))
            val partials = { file: File ->
                PartialFileSink(file) { if (it == old) throw refusal(it, EACCES) else RandomAccessFile(it, "rw") }
            }

            // When
            val result = engine.resubmitDownload(record, partials = partials).operation.result().shouldBeSuccess().data
            advanceUntilIdle()

            // Then: the fsync's refused open found the old partial unopenable, so no moving write named it, and the
            // record named the next partial with no bytes before the one GetObject, from byte 0 with If-Match, moved
            // onto the local file
            val next = DownloadDestination.partialName(local, record.id, 1)
            engine.store.writes shouldBe listOf(
                "upsert rebuilt 5 waiting",
                "upsert rebuilt 6 waiting",
                "upsert rebuilt 7 moving",
                "upsert rebuilt 8 completed",
                "delete rebuilt"
            )
            engine.store.upserted.map { it.partialName to it.bytesTransferred } shouldBe
                listOf(old.name to 1_000L, next to 0L, next to 1_000L, next to 1_000L)
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            result.localFile shouldBe local
            directory.names() shouldBe listOf("video.mp4")
        }

    @Test
    fun `a rebuilt empty download whose partial the app may no longer open moves a next partial, not that one`() =
        engineTest { engine ->
            // Given: a record an earlier process saved of an empty object, pinned at 0 of 0 bytes, every byte, as a
            // pause after its 200 leaves it, its empty partial there but no longer the app's to open, whose open fails
            // with EACCES, as after a device crash in a shared folder (spike S13, 2b), so the move's fsync is the first
            // to open it; a transport with nothing scripted
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val record = rebuiltRecord(local).copy(bytesTransferred = 0, totalBytes = 0)
            val old = File(directory, checkNotNull(record.partialName)).apply { writeBytes(ByteArray(0)) }
            engine.store.seed(record)
            val partials = { file: File ->
                PartialFileSink(file) { if (it == old) throw refusal(it, EACCES) else RandomAccessFile(it, "rw") }
            }

            // When
            val result = engine.resubmitDownload(record, partials = partials).operation.result().shouldBeSuccess().data
            advanceUntilIdle()

            // Then: the fsync found the old partial unopenable, which its 0 bytes alone couldn't tell, so no moving
            // write named it; the record named the next partial, whose fsync made it, then saved it as moving and
            // renamed it onto the local file, empty, with no request; the old partial was deleted, as it can be here
            val next = DownloadDestination.partialName(local, record.id, 1)
            engine.store.writes shouldBe listOf(
                "upsert rebuilt 5 waiting",
                "upsert rebuilt 6 waiting",
                "upsert rebuilt 7 moving",
                "upsert rebuilt 8 completed",
                "delete rebuilt"
            )
            engine.store.upserted.map { it.partialName to it.bytesTransferred } shouldBe
                listOf(old.name to 0L, next to 0L, next to 0L, next to 0L)
            engine.transport.calls.shouldBeEmpty()
            local.isFile.shouldBeTrue()
            local.length() shouldBe 0
            result.localFile shouldBe local
            directory.names() shouldBe listOf("video.mp4")
        }

    @Test
    fun `a rebuilt download whose next partial name its folder refuses too fails as the local file's, unsent`() =
        engineTest { engine ->
            // Given: a record whose partial the app may no longer open, by EACCES, in a folder that refuses any new
            // file of its name with EPERM
            val directory = folder.newFolder()
            val local = File(directory, "notes.txt")
            val record = rebuiltRecord(local)
            val old = File(directory, checkNotNull(record.partialName)).apply { writeBytes(ByteArray(400)) }
            engine.store.seed(record)
            val partials = { file: File ->
                PartialFileSink(file) { throw refusal(it, if (it == old) EACCES else EPERM) }
            }

            // When
            val error = engine.resubmitDownload(record, partials = partials).operation.result().shouldBeFailure().error
            advanceUntilIdle()

            // Then: the refused name's error, the next partial named first, with no request sent, and nothing left
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The local file's folder doesn't accept a file with this name."
            engine.store.writes shouldBe listOf(
                "upsert rebuilt 5 waiting",
                "upsert rebuilt 6 waiting",
                "upsert rebuilt 7 failed",
                "delete rebuilt"
            )
            engine.transport.calls.shouldBeEmpty()
            directory.names().shouldBeEmpty()
        }

    @Test
    fun `a directory made at the local file during the download fails the move, which leaves it, the partial gone`() =
        engineTest { engine ->
            // Given: a download whose GetObject holds after 500 of 1,000 bytes
            val client = engine.client()
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(GET, servesHeld(wholeObject(1_000), objectBytes(1_000), before = 500, gate = gate))
            val operation = client.downloadFile(S3Path.fromString("public/video.mp4"), local)
            advanceUntilIdle()
            val partialWhileRunning = directory.names()

            // When: a directory, with a file in it, is made at the local file's path, and the rest of the body comes
            local.mkdir()
            File(local, "kept.jpg").writeBytes(ByteArray(5))
            gate.complete(Unit)
            val error = operation.result().shouldBeFailure().error

            // Then: the rename refused the directory, which is as it was; the partial that held the bytes is gone
            val partialName = DownloadDestination.partialName(local, TransferId(operation.transferId))
            partialWhileRunning.single() shouldBe partialName
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The local file is a directory, which a download doesn't replace."
            local.names() shouldBe listOf("kept.jpg")
            directory.names() shouldBe listOf("video.mp4")
            operation.state shouldBe FAILED
        }

    @Test
    fun `too little free space for the rest fails the download as the local file's after its first response`() =
        engineTest { engine ->
            // Given: a volume with 1 MiB free, and a 2 MiB object whose GetObject holds after its first 64 KiB
            val client = engine.client()
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            engine.files.available = 1024L * 1024
            engine.transport.script(
                GET,
                servesHeld(wholeObject(2L * 1024 * 1024), objectBytes(2 * 1024 * 1024), 65_536)
            )

            // When
            val error = client.downloadFile(S3Path.fromString("public/video.mp4"), local).result()
                .shouldBeFailure().error

            // Then: the local file's error, naming the bytes only, those still to come once its first 64 KiB were in;
            // it was asked about the local file's directory, the one GetObject was stopped, its partial deleted, and
            // no local file made
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                "The device has room for 1048576 more bytes, too few for the download's other 2031616 bytes."
            engine.files.spaceAsked shouldContainExactly listOf(directory)
            engine.transport.calls.single().cancelled.shouldBeTrue()
            directory.names().shouldBeEmpty()
        }

    @Test
    fun `exactly the room for the rest is enough, as is a volume whose space can't be read`() = engineTest { engine ->
        // Given: a volume with exactly the bytes free, enough for Swift's check too, then one StatFs can't read; each
        // GetObject holds before its body, at its own gate, so the free space is read with all 1,000 bytes to come
        val client = engine.client()
        val directory = folder.newFolder()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        engine.transport.script(
            GET,
            servesHeld(wholeObject(1_000), objectBytes(1_000), before = 0, gate = first),
            servesHeld(wholeObject(1_000), objectBytes(1_000), before = 0, gate = second)
        )

        // When
        engine.files.available = 1_000
        val exact = client.downloadFile(S3Path.fromString("public/a.bin"), File(directory, "a.bin"))
        advanceUntilIdle()
        val askedBeforeTheFirstBody = engine.files.spaceAsked.size
        first.complete(Unit)
        val exactResult = exact.result()
        engine.files.available = null
        val unknown = client.downloadFile(S3Path.fromString("public/b.bin"), File(directory, "b.bin"))
        advanceUntilIdle()
        val askedBeforeTheSecondBody = engine.files.spaceAsked.size
        second.complete(Unit)
        val unknownResult = unknown.result()

        // Then: both complete, each asked about its space before any byte of its body came
        askedBeforeTheFirstBody shouldBe 1
        askedBeforeTheSecondBody shouldBe 2
        exactResult.shouldBeSuccess()
        unknownResult.shouldBeSuccess()
        directory.names() shouldBe listOf("a.bin", "b.bin")
    }

    @Test
    fun `a file download whose operation is released runs on, as it is persisted`() = engineTest { engine ->
        // Given: a download whose GetObject holds after 500 bytes
        val client = engine.client()
        val local = File(folder.newFolder(), "video.mp4")
        val bytes = objectBytes(1_000)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(GET, servesHeld(wholeObject(1_000), bytes, before = 500, gate = gate))
        val operation = client.downloadFile(S3Path.fromString("public/video.mp4"), local)
        advanceUntilIdle()

        // When: its operation is released, as when the GC collects it, and the body ends
        engine.release(TransferId(operation.transferId))
        advanceUntilIdle()
        val notCancelled = engine.transport.calls.single().cancelled
        gate.complete(Unit)
        advanceUntilIdle()

        // Then: never cancelled (D36): it completed into the local file, and its completed record, which no handle
        // took, stays for listTransfers
        notCancelled.shouldBeFalse()
        withClue("the local file") { local.readBytes().contentEquals(bytes).shouldBeTrue() }
        operation.state shouldBe COMPLETED
        engine.store.writes.last() shouldBe "upsert ${operation.transferId} 3 completed"
        engine.store.writes.none { it.startsWith("delete") }.shouldBeTrue()
    }

    @Test
    fun `a download that fails or is cancelled leaves a file at the local file as it was, and no partial`() =
        engineTest { engine ->
            // Given: two local files that hold older bytes, S3's 404 for the first's key, and a body for the second's
            // that holds after 40 bytes
            val client = engine.client()
            val directory = folder.newFolder()
            val missing = File(directory, "missing.jpg").apply { writeText("an older photo") }
            val kept = File(directory, "kept.jpg").apply { writeText("another older photo") }
            engine.transport.script(
                GET,
                throwing(s3Failure(404, "NoSuchKey")),
                servesHeld(wholeObject(100), objectBytes(100), before = 40)
            )

            // When: the first is downloaded; then the second, cancelled once its first bytes are in
            val notFound = client.downloadFile(S3Path.fromString("public/missing.jpg"), missing).result()
            val cancelled = client.downloadFile(S3Path.fromString("public/photo.jpg"), kept)
            advanceUntilIdle()
            val namesWhileRunning = directory.names()
            cancelled.cancel()
            val cancelledResult = cancelled.result()

            // Then: the first fails as not found, the second as cancelled, its GetObject cancelled; each local file
            // holds its older bytes, and the partial the second wrote is gone
            notFound.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3NotFoundException>()
            cancelledResult.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.transport.calls.last().cancelled.shouldBeTrue()
            namesWhileRunning.size shouldBe 3
            missing.readText() shouldBe "an older photo"
            kept.readText() shouldBe "another older photo"
            directory.names() shouldBe listOf("kept.jpg", "missing.jpg")
        }

    // The last snapshot a progress collector sees, which completes after the terminal one.
    private suspend fun <T : Any> S3Operation<T>.collectLast(): S3TransferProgress {
        var last: S3TransferProgress? = null
        progress.collect { last = it }
        return checkNotNull(last)
    }

    // What Android's open throws for [file] with [errno]: a FileNotFoundException, the ErrnoException its cause.
    private fun refusal(file: File, errno: Int) =
        FileNotFoundException("${file.path}: open failed").apply { initCause(ErrnoException("open", errno)) }

    // The record an earlier process saved of a download of public/video.mp4 into [local], pinned at 400 of 1,000 bytes.
    private fun rebuiltRecord(local: File) = TransferRecord(
        id = TransferId("rebuilt"),
        revision = 4,
        sequence = 9,
        kind = TransferKind.DOWNLOAD_FILE,
        status = TransferStatus.IN_PROGRESS,
        key = "public/video.mp4",
        createdAtMs = 1_234,
        updatedAtMs = 5_678,
        localPath = local,
        partialName = DownloadDestination.partialName(local, TransferId("rebuilt")),
        pinnedETag = ETAG_1,
        bytesTransferred = 400,
        totalBytes = 1_000
    )

    private companion object {
        // Linux's values, as Android's open gives them.
        const val EPERM = 1
        const val EACCES = 13
    }
}
