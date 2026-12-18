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

import android.app.ActivityManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy.REPLACE
import androidx.work.WorkInfo
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.internal.coordinator.Reattach
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.transport.DeviceCeiling
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * downloadData through the client, as Swift's DownloadDataTests test it, on the engine harness's runtime: a fake
 * transport and virtual time behind a real AmplifyS3Client. The request each download sends, where it runs, its value,
 * its check order, the device's ceiling, what it never writes, and when it wants the hold. Building the client reads
 * `android.os.Build`, hence Robolectric.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadDataTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val defaultScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)

    // A client whose transfers run on [engine]'s runtime, so on its fake transport and virtual time.
    private fun EngineHarness.client(
        configuration: AmplifyS3ClientConfiguration = testConfiguration,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()
    ) = testClient(configuration = configuration, options = options, runtime = runtime)

    @Test
    fun `a download sends one GetObject of its key with its range, and no If-Match`() = engineTest { engine ->
        // Given: a client for my-app-bucket in us-east-1, and S3's 206 for the range
        val client = engine.client()
        val bytes = objectBytes(100)
        engine.transport.script(GET, serves(partialObject(100, 199, 5_000), bytes))

        // When: it downloads bytes 100 to 199 of public/photo.jpg
        val operation = client.downloadData(
            S3Path.fromString("public/photo.jpg"),
            S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(100, 199) }
        )
        val result = operation.result().shouldBeSuccess().data

        // Then: one GetObject of the key in the default bucket and region, unaccelerated, for bytes=100-199 with no
        // If-Match; its value is the range's bytes
        val get = engine.transport.gets.single()
        get.target shouldBe ObjectTarget(defaultScope, "public/photo.jpg", accelerate = false)
        get.range shouldBe S3ByteRange.Closed(100, 199)
        get.ifMatch shouldBe null
        result.data shouldBe bytes
    }

    @Test
    fun `acceleration comes from the options, else the client`() = engineTest { engine ->
        // Given: a client without acceleration and one with it, on the same bucket
        val plain = engine.client()
        val accelerated = engine.client(options = AmplifyS3ClientOptions { useAccelerateEndpoint = true })
        val downloads = listOf(plain to null, plain to true, accelerated to null, accelerated to false)
        repeat(downloads.size) { engine.transport.script(GET, serves(wholeObject(10), objectBytes(10))) }

        // When: the first downloads with the option unset, then true; the second with it unset, then false
        val operations = downloads.map { (client, accelerate) ->
            client.downloadData(
                S3Path.fromString("public/photo.jpg"),
                S3DownloadDataOptions { useAccelerateEndpoint = accelerate }
            )
        }
        operations.forEach { it.result().shouldBeSuccess() }

        // Then: unaccelerated, accelerated, accelerated, unaccelerated, none with a range (D33)
        engine.transport.gets.map { it.target.accelerate } shouldBe listOf(false, true, true, false)
        engine.transport.gets.map { it.range } shouldBe listOf(null, null, null, null)
    }

    @Test
    fun `a download from another bucket runs on that bucket's coordinator`() = engineTest { engine ->
        // Given: a client whose buckets has "archive", my-archive in ap-south-1
        val client = engine.client(
            configuration = testConfiguration.copy(
                buckets = mapOf("archive" to S3BucketInfo("my-archive", "ap-south-1"))
            )
        )
        repeat(2) { engine.transport.script(GET, servesHeld(wholeObject(10), objectBytes(10), before = 5)) }

        // When: it downloads from fromBucketInfo my-other-bucket in us-west-2, and from fromOutputs "archive"
        val other = S3Bucket.fromBucketInfo(S3BucketInfo("my-other-bucket", "us-west-2"))
        val operations = listOf(other, S3Bucket.fromOutputs("archive")).map { bucket ->
            client.downloadData(S3Path.fromString("public/photo.jpg"), S3DownloadDataOptions { this.bucket = bucket })
        }
        advanceUntilIdle()

        // Then: each GetObject went to its bucket and region, and each transfer is on its own scope's coordinator, of
        // the two built
        val scopes = listOf(ScopeKey.of("my-other-bucket", "us-west-2"), ScopeKey.of("my-archive", "ap-south-1"))
        engine.transport.gets.map { it.target.scope } shouldBe scopes
        engine.runtime.registry.all.map { it.scope } shouldBe scopes
        scopes.zip(operations).forEach { (scope, operation) ->
            withClue(scope) {
                engine.runtime.registry.coordinator(scope).snapshot().transfers.map { it.value } shouldBe
                    listOf(operation.transferId)
            }
        }
        operations.forEach { it.cancel() }
    }

    @Test
    fun `a download's value is the object's bytes and the object its response describes`() = engineTest { engine ->
        // Given: a client, and S3's 200 for public/photo.jpg with the headers it sends with an object
        val client = engine.client()
        val bytes = objectBytes(100)
        val response = wholeObject(
            size = 100,
            versionId = "version-1",
            lastModifiedMs = Instant.parse("2026-10-21T07:28:00Z").toEpochMilliseconds(),
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100", "color" to "blue")
        )
        engine.transport.script(GET, serves(response, bytes))

        // When
        val operation = client.downloadData(S3Path.fromString("public/photo.jpg"))
        val result = operation.result().shouldBeSuccess().data

        // Then: the bytes, and an item with the key, the size, the date, the ETag with its quotes, the content type,
        // the metadata and the version ID; the final snapshot is 100 of 100 bytes, completed
        result.data shouldBe bytes
        result.item shouldBe S3Item(
            path = "public/photo.jpg",
            size = 100,
            lastModified = Instant.parse("2026-10-21T07:28:00Z"),
            eTag = ETAG_1,
            contentType = "image/jpeg",
            metadata = mapOf("camera" to "X100", "color" to "blue"),
            versionId = "version-1"
        )
        operation.collectLast() shouldBe S3TransferProgress(100, 100, COMPLETED)
    }

    @Test
    fun `a ranged download's item has the whole object's size`() = engineTest { engine ->
        // Given: S3's 206 for bytes 100 to 199 of a 5,000-byte object
        val client = engine.client()
        val bytes = objectBytes(100)
        engine.transport.script(GET, serves(partialObject(100, 199, 5_000), bytes))

        // When
        val operation = client.downloadData(
            S3Path.fromString("public/photo.jpg"),
            S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(100, 199) }
        )
        val result = operation.result().shouldBeSuccess().data

        // Then: the range's bytes, the whole object's size, and 100 of 100 bytes completed
        result.data shouldBe bytes
        result.item.size shouldBe 5_000
        result.item.eTag shouldBe ETAG_1
        operation.state shouldBe COMPLETED
        operation.collectLast() shouldBe S3TransferProgress(100, 100, COMPLETED)
    }

    @Test
    fun `a ranged download is taken only if its response holds the range`() = engineTest { engine ->
        // Given: downloads of bytes 1,000 to 1,999, and of bytes from 0 to the largest offset, which an endpoint that
        // ignores Range answers with the whole 9,000-byte object
        val client = engine.client()
        val object9000 = objectBytes(9_000)
        repeat(2) { engine.transport.script(GET, serves(wholeObject(9_000), object9000)) }

        // When
        val ignored = client.downloadData(
            S3Path.fromString("public/video.mp4"),
            S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(1_000, 1_999) }
        )
        val whole = client.downloadData(
            S3Path.fromString("public/video.mp4"),
            S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(0, Long.MAX_VALUE) }
        )
        advanceUntilIdle()

        // Then: the first failed with the service error that says so, after its one GetObject; the second's value is
        // the whole object, which is its range
        val error = ignored.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ServiceException>()
        error.message shouldBe "The response is not the byte range asked for. S3 returned HTTP 200."
        error.recoverySuggestion shouldBe "Check the endpoint and any HTTP interceptors set in configureClient: S3 " +
            "answers a range with its bytes."
        error.statusCode shouldBe 200
        whole.result().shouldBeSuccess().data.data shouldBe object9000
        engine.transport.gets.size shouldBe 2
    }

    @Test
    fun `a whole download takes any 2xx of its first attempt, as Swift's does`() = engineTest { engine ->
        // Given: a download of a whole object, which an endpoint answers with a 206 of its first 500 of 1,000 bytes
        val client = engine.client()
        val bytes = objectBytes(500)
        engine.transport.script(GET, serves(partialObject(0, 499, 1_000), bytes))

        // When
        val operation = client.downloadData(S3Path.fromString("public/video.mp4"))
        val result = operation.result().shouldBeSuccess().data

        // Then: as Swift reads a new download's file without a range unchecked, the value is the 500 bytes, its item
        // with the whole object's size, and 500 of 500 completed, after one GetObject
        result.data shouldBe bytes
        result.item.size shouldBe 1_000
        operation.collectLast() shouldBe S3TransferProgress(500, 500, COMPLETED)
        engine.transport.gets.size shouldBe 1
    }

    @Test
    fun `a bucket that is not valid fails the operation at once, with no coordinator`() = engineTest { engine ->
        // Given: a client with no buckets entries, and one with acceleration on
        val client = engine.client()
        val accelerated = engine.client(options = AmplifyS3ClientOptions { useAccelerateEndpoint = true })

        // When: it downloads from fromOutputs "photos", and the other from a bucket whose name has a dot
        val missing = client.downloadData(
            S3Path.fromString("public/photo.jpg"),
            S3DownloadDataOptions { bucket = S3Bucket.fromOutputs("photos") }
        )
        val dotted = accelerated.downloadData(
            S3Path.fromString("public/photo.jpg"),
            S3DownloadDataOptions { bucket = S3Bucket.fromBucketInfo(S3BucketInfo("my.dotted.bucket", "us-east-1")) }
        )

        // Then: each operation has already failed, the first as validation naming the bucket, the second as
        // configuration (D33); no coordinator was built and nothing was sent
        missing.state shouldBe FAILED
        dotted.state shouldBe FAILED
        val validation = missing.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>()
        validation.message shouldBe "No bucket named \"photos\" is in AmplifyS3ClientConfiguration.buckets."
        dotted.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
        missing.collectLast() shouldBe S3TransferProgress(0, null, FAILED)
        engine.runtime.registry.all.shouldBeEmpty()
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `a range or path that is not valid fails through the transfer, and nothing is sent`() = engineTest { engine ->
        // Given: a client without an identity ID provider
        val client = engine.client()
        val photo = S3Path.fromString("public/photo.jpg")

        // When: it downloads bytes -1 to 10, bytes 10 to 1, an empty path, a path that starts with "/", and an identity
        // path
        val operations = listOf(
            client.downloadData(photo, S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(-1, 10) }),
            client.downloadData(photo, S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(10, 1) }),
            client.downloadData(S3Path.fromString("")),
            client.downloadData(S3Path.fromString("/public/photo.jpg")),
            client.downloadData(S3Path.fromIdentityId { "private/$it/photo.jpg" })
        )
        val coordinators = engine.runtime.registry.all.size
        val errors = operations.map { it.result().shouldBeFailure().error }

        // Then: each went to the bucket's coordinator and failed there: validation for the ranges, naming their ends,
        // and the paths, and configuration for the missing provider; nothing was sent
        coordinators shouldBe 1
        errors[0].shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
            "bytesRange starts at byte -1; it must start at byte 0 or later."
        errors[1].shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
            "bytesRange ends at byte 1, before its first byte, 10."
        errors[2].shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe "The path is empty."
        errors[3].shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe "The path starts with \"/\"."
        errors[4].shouldBeInstanceOf<AmplifyS3ConfigurationException>().message shouldBe
            "S3Path.fromIdentityId needs an identity ID provider, and this client has none."
        operations.map { it.state } shouldBe List(operations.size) { FAILED }
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `a range that is not valid fails before the path resolves`() = engineTest { engine ->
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

        // When: it downloads Closed(-1, 10) and From(-1) of an identity path
        val errors = listOf(S3ByteRange.Closed(-1, 10), S3ByteRange.From(-1)).map { range ->
            client.downloadData(
                S3Path.fromIdentityId { "private/$it/photo.jpg" },
                S3DownloadDataOptions { bytesRange = range }
            ).result().shouldBeFailure().error
        }

        // Then: each failed with the range's validation error, the provider was never called, and nothing was sent
        errors.forEach { error ->
            error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "bytesRange starts at byte -1; it must start at byte 0 or later."
        }
        calls.get() shouldBe 0
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `an identity path is resolved once, however many attempts the download makes`() = engineTest { engine ->
        // Given: a client whose identity ID provider counts its calls, and a download it pauses and resumes
        val calls = AtomicInteger()
        val client = engine.client(
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider {
                    calls.incrementAndGet()
                    "us-east-1:abcd"
                }
            }
        )
        val bytes = objectBytes(1_000)
        engine.transport.script(
            GET,
            servesHeld(wholeObject(1_000), bytes, before = 400),
            serves(partialObject(400, 999, 1_000), bytes.copyOfRange(400, 1_000))
        )
        val operation = client.downloadData(S3Path.fromIdentityId { "private/$it/photo.jpg" })
        advanceUntilIdle()

        // When
        operation.pause()
        advanceUntilIdle()
        operation.resume()
        val result = operation.result().shouldBeSuccess().data

        // Then: both attempts sent the key with the identity ID, which the provider gave once; the item's path is it
        engine.transport.gets.map { it.target.key } shouldBe List(2) { "private/us-east-1:abcd/photo.jpg" }
        calls.get() shouldBe 1
        result.item.path shouldBe "private/us-east-1:abcd/photo.jpg"
        result.data shouldBe bytes
    }

    @Test
    fun `a download past the device's ceiling, an eighth of its RAM here, fails with validation`() =
        engineTest { engine ->
            // Given: a device whose ActivityManager gives 8,000 bytes of RAM, for a ceiling of 1,000 bytes, below half
            // this JVM's heap, which the process reads afresh at its first download's allocation; and S3's 200s for
            // objects of 1,000 and 1,001 bytes
            val app = ApplicationProvider.getApplicationContext<Context>()
            val activities = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            shadowOf(activities).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8_000 })
            val previous = DeviceCeiling.replaceProcessCeilingForTests(null)
            try {
                val client = engine.client()
                engine.transport.script(
                    GET,
                    serves(wholeObject(1_000), objectBytes(1_000)),
                    serves(wholeObject(1_001), objectBytes(1_001))
                )

                // When: the first download is made, then run, then the second
                val first = client.downloadData(S3Path.fromString("public/a.bin"))
                val readAtCall = DeviceCeiling.replaceProcessCeilingForTests(null)
                val fits = first.result()
                val past = client.downloadData(S3Path.fromString("public/b.bin")).result()

                // Then: the call read no ceiling, which its run then did; the object at the ceiling downloaded; the
                // one past it failed at its response with the ceiling's validation error, pointing to downloadFile,
                // with no cause; one GetObject each
                readAtCall.shouldBeNull()
                fits.shouldBeSuccess().data.data shouldBe objectBytes(1_000)
                val error = past.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>()
                error.message shouldBe "The download is 1001 bytes, more than the 1000 bytes of memory one download " +
                    "may use in this app."
                error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a smaller " +
                    "bytesRange of it."
                error.cause.shouldBeNull()
                engine.transport.gets.size shouldBe 2
            } finally {
                DeviceCeiling.replaceProcessCeilingForTests(previous)
            }
        }

    @Test
    fun `a download is never persisted, so it writes nothing and opens no store, finished or paused`() =
        engineTest { engine ->
            // Given: a client, a download that finishes and one that is paused
            val client = engine.client()
            engine.transport.script(
                GET,
                serves(wholeObject(10), objectBytes(10)),
                servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100)
            )

            // When
            val finished = client.downloadData(S3Path.fromString("public/a.jpg"))
            finished.result().shouldBeSuccess()
            val paused = client.downloadData(S3Path.fromString("public/b.jpg"))
            advanceUntilIdle()
            paused.pause()
            advanceUntilIdle()

            // Then: the store was never opened, loaded or written, and the coordinator holds only the paused one, the
            // finished one forgotten once delivered, as nothing could list it (D48)
            engine.store.log.shouldBeEmpty()
            val coordinator = engine.runtime.registry.coordinator(defaultScope)
            coordinator.snapshot().transfers.map { it.value } shouldBe listOf(paused.transferId)
            coordinator.snapshot().pendingWrites shouldBe 0

            // And: listTransfers lists neither, never a downloadData (D37); its call reads the store, as any call does
            client.listTransfers().shouldBeSuccess().data.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            paused.cancel()
        }

    @Test
    fun `a download wants the hold only while the app is known not to be visible`() = engineTest(
        // The grant unread, as a production coordinator's is until its monitor's first read: the gate is closed
        gate = {
            RunGate(
                GrantState(visible = false, holdAttached = false, epoch = 0, known = false),
                NetworkState(available = true, validated = true, blocked = false, epoch = 0)
            )
        },
        holds = true
    ) { engine ->
        // Given: a client, and S3's 200 for a download, whose body holds after 100 of its 1,000 bytes
        val client = engine.client()
        val coordinator = engine.runtime.registry.coordinator(defaultScope)
        val fake = checkNotNull(engine.holds)
        val rest = CompletableDeferred<Unit>()
        val bytes = objectBytes(1_000)
        engine.transport.script(GET, servesHeld(wholeObject(1_000), bytes, before = 100, gate = rest))

        // When: it downloads before the grant's first read
        val operation = client.downloadData(S3Path.fromString("public/video.mp4"))
        runCurrent()

        // Then: it waits behind the closed gate, runnable, and asks nothing of WorkManager: an unread grant isn't a
        // hidden app
        operation.state shouldBe S3TransferState.WAITING
        coordinator.snapshot().holdRunnable shouldBe 1
        engine.transport.gets.shouldBeEmpty()
        fake.queries.shouldBeEmpty()

        // When: the first read finds the app visible
        coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        runCurrent()

        // Then: its GetObject runs, and still nothing is asked
        operation.state shouldBe S3TransferState.IN_PROGRESS
        engine.transport.gets shouldHaveSize 1
        fake.queries.shouldBeEmpty()
        coordinator.snapshot().hold.wanted shouldBe false

        // When: the app stops being visible
        coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        runCurrent()

        // Then: the hold rose: one query of the download's scope, and one expedited REPLACE
        fake.queries shouldBe listOf(defaultScope)
        fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)

        // When: WorkManager runs the work, whose run attaches, and the app is visible again for 4.9 s
        val run = fake.start(defaultScope)
        runCurrent()
        coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(run)
        coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
        runCurrent()
        advanceTimeBy(4_900)
        runCurrent()

        // Then: the run is still held
        coordinator.snapshot().hold.finishing.shouldBeEmpty()
        fake.runningIds shouldBe setOf(run)

        // When: 5 s have passed
        advanceTimeBy(100)
        runCurrent()

        // Then: the hold fell: the run was let go idle and its work succeeded, with nothing more asked, while the
        // download ran on
        fake.work.infos(defaultScope).map { it.state } shouldBe listOf(WorkInfo.State.SUCCEEDED)
        coordinator.snapshot().hold.run {
            wanted shouldBe false
            runs.shouldBeEmpty()
        }
        fake.queries shouldHaveSize 1
        fake.enqueues shouldHaveSize 1
        operation.state shouldBe S3TransferState.IN_PROGRESS

        // When: the rest of the body arrives
        rest.complete(Unit)

        // Then: the download completes with the object's bytes
        operation.result().shouldBeSuccess().data.data shouldBe bytes
    }

    // Known limit 5 under PR 20's predicate as it stands; deciding G9 for a downloadData-only coordinator may flip it.
    @Test
    fun `a hidden download in a process without the scope's lock holds it for only 5 s, then waits until visible`() =
        engineTest(
            // Another process holds the scope's lock, so the store is memory-only; the app is known to be hidden, and
            // the test's gate hears no hold run, so it stays closed until the app is visible
            store = RecordingTransferStore(mode = StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)),
            gate = {
                RunGate(
                    GrantState(visible = false, holdAttached = false, epoch = 0),
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)
                )
            },
            holds = true
        ) { engine ->
            // Given: a client, and S3's 200 for a download
            val client = engine.client()
            val coordinator = engine.runtime.registry.coordinator(defaultScope)
            val fake = checkNotNull(engine.holds)
            val bytes = objectBytes(1_000)
            engine.transport.script(GET, serves(wholeObject(1_000), bytes))

            // When: it downloads while the app is hidden
            val operation = client.downloadData(S3Path.fromString("public/video.mp4"))
            runCurrent()

            // Then: it waits behind the closed gate, and the hold rose before any store was read: one query of the
            // download's scope, and one expedited REPLACE
            operation.state shouldBe S3TransferState.WAITING
            engine.transport.gets.shouldBeEmpty()
            engine.store.log.shouldBeEmpty()
            fake.queries shouldBe listOf(defaultScope)
            fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)

            // When: WorkManager runs the work, whose run attaches and opens the store, and 4.9 s pass
            val run = fake.start(defaultScope)
            runCurrent()
            advanceTimeBy(4_900)
            runCurrent()

            // Then: the store found the lock held elsewhere, so nothing here wants the hold, and the run is held only
            // by the debounce
            engine.store.log shouldBe listOf("open")
            coordinator.snapshot().run {
                reattach shouldBe Reattach.Refused(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
                hold.wanted shouldBe true
                hold.runs.map { it.id } shouldBe listOf(run)
                hold.finishing.shouldBeEmpty()
            }

            // When: 5 s have passed
            advanceTimeBy(100)
            runCurrent()

            // Then: the run was let go idle and its work succeeded, while the download still waits
            fake.work.infos(defaultScope).map { it.state } shouldBe listOf(WorkInfo.State.SUCCEEDED)
            coordinator.snapshot().hold.run {
                wanted shouldBe false
                runs.shouldBeEmpty()
            }
            operation.state shouldBe S3TransferState.WAITING

            // When: it is paused and resumed while the app is still hidden, a runnable transition
            operation.pause()
            runCurrent()
            operation.resume()
            runCurrent()

            // Then: nothing more is asked of WorkManager, and no GetObject is sent
            fake.queries shouldHaveSize 1
            fake.enqueues shouldHaveSize 1
            engine.transport.gets.shouldBeEmpty()

            // When: the app is visible again
            coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))

            // Then: one GetObject runs, and the download completes with the object's bytes, with nothing more asked
            operation.result().shouldBeSuccess().data.data shouldBe bytes
            engine.transport.gets shouldHaveSize 1
            fake.queries shouldHaveSize 1
            fake.enqueues shouldHaveSize 1
        }

    // The last snapshot a progress collector sees, which completes after the terminal one.
    private suspend fun <T : Any> S3Operation<T>.collectLast(): S3TransferProgress {
        var last: S3TransferProgress? = null
        progress.collect { last = it }
        return checkNotNull(last)
    }
}
