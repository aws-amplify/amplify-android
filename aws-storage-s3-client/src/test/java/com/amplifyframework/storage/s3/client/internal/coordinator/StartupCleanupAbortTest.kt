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

import android.app.ActivityManager.RunningAppProcessInfo
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.Importance
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.record
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testPlatformMonitors
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import io.mockk.verify
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Startup cleanup's aborts of finished records' multipart uploads (§5.18, D51, T4): who sends them, at most 4 in flight
 * with transfers' own, and how each answer settles the records waiting for it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupAbortTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val uploaded = TransferValue.Upload(S3UploadResult(S3Item("a.txt")))

    // A transfer of this process that aborts multipart upload [uploadId], as a cancelled multipart upload does, and
    // ends at once.
    private fun EngineHarness.ownAbort(uploadId: String) {
        val id = TransferId.random()
        val abort = AbortRequest(ObjectTarget(photos, "own.txt", accelerate = false), uploadId)
        val machine = ScriptedMachine(id) { event ->
            if (event == TransferEvent.Start) {
                listOf(TransferAction.AbortUpload(abort), TransferAction.Finish(Result.Success(uploaded)))
            } else {
                emptyList()
            }
        }
        submit(machine, id)
    }

    private fun EngineHarness.warnings() = logger.messages.filter { it.first == LogLevel.Warn }.map { it.second }

    private fun S3Transfer.upload(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation

    @Test
    fun `a delivered record still to be aborted goes once its abort clears, sent once a context is available`() =
        engineTest { engine ->
            // Given: a failed multipart upload whose result was taken, but whose abort never went
            engine.store.seed(earlierRecord("failed", status = FAILED, delivered = true, uploadId = "mpu-1"))
            engine.transport.script(ABORT, returning(Unit))

            // When: the store is read, and later a client binds
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val beforeBind = engine.transport.calls.size
            engine.coordinator.bind(engine.context)
            advanceUntilIdle()

            // Then: nothing was sent before the bind; then one abort of the record's upload, its key and bucket
            beforeBind shouldBe 0
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            (engine.transport.calls.single().request as AbortRequest).target.run {
                key shouldBe "public/failed.jpg"
                scope shouldBe photos
            }
            engine.store.writes shouldBe listOf("delete-all failed")
        }

    @Test
    fun `an undelivered record loses its upload ID once its abort clears, at its next revision, keeping its date`() =
        engineTest { engine ->
            // Given: a cancelled multipart upload, its result never listed, whose abort never went
            engine.store.seed(earlierRecord("cancelled", status = CANCELLED, ageMs = days(2), uploadId = "mpu-1"))
            engine.transport.script(ABORT, returning(Unit))

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: kept for a list, without the upload ID; a rewrite dates nothing (§5.11), so its 7 days still run
            // from its terminal write
            engine.store.writes shouldBe listOf("upsert cancelled 4 cancelled")
            engine.store.record("cancelled").shouldNotBeNull().run {
                uploadId.shouldBeNull()
                updatedAtMs shouldBe EPOCH_MS - days(2)
                delivered shouldBe false
            }
        }

    @Test
    fun `an unrebuilt multipart record is aborted once a client can, and loses its upload ID once the abort clears`() =
        unrebuiltMultipartRecordAborted(returning(Unit))

    @Test
    fun `an unrebuilt multipart record is aborted once a client can, and loses its upload ID once S3 refuses it`() =
        unrebuiltMultipartRecordAborted(throwing(s3Failure(403, "AccessDenied")))

    // Swift's testAnUnrebuiltMultipartRecordIsAbortedOnceAClientCanAndLosesItsUploadId, with S3 answering the abort with
    // [answer]: a multipart upload saved with neither its file nor its part size, which reattach can't rebuild, is
    // failed and kept as its failed copy, which the cleanup sees, so its abort is sent once a client binds, and the
    // record lets go of its upload ID, as its kept result does.
    private fun unrebuiltMultipartRecordAborted(answer: Answer) = engineTest { engine ->
        // Given: an upload saved in progress at revision 3 as upload mpu-1, read by a warm start with no client's
        // context
        engine.store.seed(earlierRecord("upload-1", uploadId = "mpu-1"))
        engine.transport.script(ABORT, answer)
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val beforeBind = engine.transport.calls.size

        // When: a client binds, and then lists the transfers
        engine.coordinator.bind(engine.context)
        advanceUntilIdle()
        val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
        advanceUntilIdle()

        // Then: before the bind S3 got no call; after it, one abort of mpu-1; the record was written failed at revision
        // 4 with mpu-1, then at 5 without it; the list has it, failed with the transfer error, and deletes it
        beforeBind shouldBe 0
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.upserted.map { listOf(it.revision, it.status, it.uploadId) } shouldBe
            listOf(listOf(4L, FAILED, "mpu-1"), listOf(5L, FAILED, null))
        listed.map { it.transferId } shouldBe listOf("upload-1")
        listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
        engine.store.writes shouldBe listOf("upsert upload-1 4 failed", "upsert upload-1 5 failed", "delete upload-1")
    }

    @Test
    fun `an undelivered record listed while its abort is in flight goes once it clears`() = engineTest { engine ->
        // Given: a cancelled multipart upload's result no handle got, mpu-1, whose abort S3 holds, then confirms
        engine.store.seed(earlierRecord("upload-1", status = CANCELLED, uploadId = "mpu-1"))
        val answer = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answer, returning(Unit)))

        // When: the transfers are listed while the abort is held, and then it goes through
        val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
        advanceUntilIdle()
        val marked = engine.store.upserted.map { listOf(it.revision, it.delivered, it.uploadId) }
        answer.complete(Unit)
        advanceUntilIdle()

        // Then: the list has it, cancelled, and writes it at revision 4, delivered, with its upload ID; once the abort
        // clears the record goes (Swift's testAnUndeliveredRecordListedWhileItsAbortIsInFlightGoesOnceItClears)
        listed.map { it.transferId } shouldBe listOf("upload-1")
        listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        marked shouldBe listOf(listOf(4L, true, "mpu-1"))
        engine.store.writes shouldBe listOf("upsert upload-1 4 cancelled", "delete-all upload-1")
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `a store write that fails during cleanup fails nothing`() = engineTest(
        store = RecordingTransferStore(failing = { it == "upsert upload-1 4 cancelled" })
    ) { engine ->
        // Given: a cancelled multipart upload's result no handle got, mpu-1, whose abort S3 confirms, in a store that
        // fails the write of the record without its upload ID
        engine.store.seed(earlierRecord("upload-1", status = CANCELLED, uploadId = "mpu-1"))
        engine.transport.script(ABORT, returning(Unit))

        // When: the store is read and cleaned up, and then the transfers are listed twice
        engine.startCleanup()
        advanceUntilIdle()
        val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
        advanceUntilIdle()
        val again = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data

        // Then: the writer logs that the transfer is no longer saved, and deleted its record (D49), as Swift's does;
        // the first list has it, its result the cancel, and the second is empty
        // (Swift's testAStoreWriteThatFailsDuringCleanupFailsNothing)
        engine.logger.messages.map { it.second } shouldContain
            "Transfer upload-1 in store ${photos.hash16} is no longer saved: a write failed."
        listed.map { it.transferId } shouldBe listOf("upload-1")
        listed.single().upload().result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        again.shouldBeEmpty()
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `S3's not found clears an owed abort, NoSuchUpload, NoSuchBucket and a 404 with no code alike`() =
        engineTest { engine ->
            // Given: three delivered records whose uploads S3 no longer has
            engine.store.seed(
                earlierRecord("a", status = FAILED, delivered = true, uploadId = "mpu-a"),
                earlierRecord("b", status = FAILED, delivered = true, uploadId = "mpu-b"),
                earlierRecord("c", status = FAILED, delivered = true, uploadId = "mpu-c")
            )
            engine.transport.script(
                ABORT,
                throwing(s3Failure(404, "NoSuchUpload")),
                throwing(s3Failure(404, "NoSuchBucket")),
                throwing(s3Failure(404))
            )

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: each record went as its abort ended, and nothing was worth a warning
            engine.store.writes shouldBe listOf("delete-all a", "delete-all b", "delete-all c")
            engine.warnings().shouldBeEmpty()
        }

    @Test
    fun `an abort S3 refuses with AccessDenied settles its records and warns with its upload ID`() =
        engineTest { engine ->
            // Given: a delivered and an undelivered record, whose aborts S3 refuses, as without s3:AbortMultipartUpload
            engine.store.seed(
                earlierRecord("delivered", status = FAILED, delivered = true, uploadId = "mpu-1"),
                earlierRecord("listed", status = CANCELLED, ageMs = days(1), uploadId = "mpu-2")
            )
            engine.transport.script(
                ABORT,
                throwing(s3Failure(403, "AccessDenied")),
                throwing(s3Failure(403, "AccessDenied"))
            )

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: the delivered one went; the other lost its upload ID, so no later run sends its abort again; each
            // refusal warned, in the order sent, oldest record first
            engine.store.record("delivered").shouldBeNull()
            engine.store.record("listed").shouldNotBeNull().uploadId.shouldBeNull()
            engine.warnings() shouldBe listOf("mpu-2", "mpu-1").map { uploadId ->
                "Transfer coordinator ${photos.hash16} was refused the abort of multipart upload $uploadId " +
                    "(AccessDenied): the credentials need s3:AbortMultipartUpload. No record keeps the upload; its " +
                    "parts stay until the bucket's lifecycle rule removes them."
            }
            engine.logger.causes.filterNotNull().shouldBeEmpty()
        }

    @Test
    fun `an abort that fails keeps the record for the next launch, a 403 with another code or a 503`() =
        engineTest { engine ->
            // Given: two delivered records, a day old, whose aborts fail with credentials S3 didn't take, and with a 503
            // SlowDown each time, past throttling's 1 + 7 tries (§5.7)
            engine.store.seed(
                earlierRecord("rejected", status = FAILED, delivered = true, ageMs = days(1), uploadId = "mpu-1"),
                earlierRecord("busy", status = FAILED, delivered = true, ageMs = days(1), uploadId = "mpu-2")
            )
            engine.transport.script(
                ABORT,
                throwing(s3Failure(403, "InvalidAccessKeyId")),
                *Array(8) { throwing(s3Failure(503, "SlowDown")) }
            )

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: nothing was written; both records keep their upload IDs, and each failure warns with its upload ID
            engine.store.writes.shouldBeEmpty()
            engine.store.record("rejected").shouldNotBeNull().uploadId shouldBe "mpu-1"
            engine.store.record("busy").shouldNotBeNull().uploadId shouldBe "mpu-2"
            engine.warnings().toSet() shouldBe setOf("mpu-1", "mpu-2").map { uploadId ->
                "Transfer coordinator ${photos.hash16} could not abort multipart upload $uploadId, whose parts S3 " +
                    "keeps until a later cleanup aborts it, for at most 7 days, or the bucket's lifecycle rule " +
                    "removes them."
            }.toSet()
        }

    @Test
    fun `an abort failing 7 days and a millisecond after its record's last write settles it, exactly 7 not`() =
        engineTest { engine ->
            // Given: delivered records last written 7 days and a millisecond ago and exactly 7 days ago, and an
            // undelivered one 8 days old, whose aborts S3 answers with 403s no retry gets past
            engine.store.seed(
                earlierRecord("older", status = FAILED, delivered = true, ageMs = days(7) + 1, uploadId = "mpu-1"),
                earlierRecord("exact", status = FAILED, delivered = true, ageMs = days(7), uploadId = "mpu-2"),
                earlierRecord("stale", status = CANCELLED, ageMs = days(8), uploadId = "mpu-3")
            )
            engine.transport.script(
                ABORT,
                throwing(s3Failure(403, "InvalidAccessKeyId")),
                throwing(s3Failure(403, "InvalidAccessKeyId")),
                throwing(s3Failure(403, "InvalidAccessKeyId"))
            )

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: the stale result and the older record went, oldest first, the parts left to the lifecycle rule;
            // the other waits for a later run
            engine.transport.abortsSent shouldBe listOf("mpu-3", "mpu-1", "mpu-2")
            engine.store.record("stale").shouldBeNull()
            engine.store.record("older").shouldBeNull()
            engine.store.record("exact").shouldNotBeNull().uploadId shouldBe "mpu-2"
            val givenUp =
                "Transfer coordinator ${photos.hash16} gives up on the abort of a multipart upload that has " +
                    "failed for more than 7 days, which 1 records named; its parts stay until the bucket's lifecycle " +
                    "rule removes them."
            engine.warnings() shouldBe listOf(
                givenUp,
                givenUp,
                "Transfer coordinator ${photos.hash16} could not abort multipart upload mpu-2, whose parts S3 keeps " +
                    "until a later cleanup aborts it, for at most 7 days, or the bucket's lifecycle rule removes them."
            )
        }

    @Test
    fun `cleanup sends at most four aborts at once, and each that ends sends the next`() = engineTest { engine ->
        // Given: six delivered records still to be aborted, whose aborts S3 holds until each is let go
        val uploads = (1..6).map { "mpu-$it" }
        engine.store.seed(
            *uploads.map { earlierRecord(it.removePrefix("mpu-"), status = FAILED, delivered = true, uploadId = it) }
                .toTypedArray()
        )
        val answers = uploads.map { CompletableDeferred<Unit>() }
        engine.transport.script(ABORT, *answers.map { waitsFor(it, returning(Unit)) }.toTypedArray())

        // When: the cleanup starts
        engine.startCleanup()
        advanceUntilIdle()

        // Then: four were sent; two wait, in order
        engine.transport.abortsSent shouldBe uploads.take(4)
        engine.coordinator.snapshot().run {
            abortsRunning shouldBe 4
            cleanup.queuedAborts shouldBe uploads.drop(4)
        }

        // When: the first ends, then the rest
        answers[0].complete(Unit)
        advanceUntilIdle()
        val afterFirst = engine.transport.abortsSent
        answers.forEach { it.complete(Unit) }
        advanceUntilIdle()

        // Then: one more went as the first ended, never more than four at once, and every record went
        afterFirst shouldBe uploads.take(5)
        engine.transport.abortsSent shouldBe uploads
        engine.transport.mostConcurrent shouldBe 4
        engine.store.stored.shouldBeEmpty()
        engine.coordinator.snapshot().abortsRunning shouldBe 0
    }

    @Test
    fun `the 4 in flight count a transfer's own aborts, which go before the cleanup's`() = engineTest { engine ->
        // Given: three aborts of transfers here, held by S3, then the cleanup's two, and a fourth of a transfer's own,
        // each held but the cleanup's second
        val own = (1..4).map { CompletableDeferred<Unit>() }
        val firstCleanup = CompletableDeferred<Unit>()
        engine.transport.script(
            ABORT,
            *own.take(3).map { waitsFor(it, returning(Unit)) }.toTypedArray(),
            waitsFor(firstCleanup, returning(Unit)),
            waitsFor(own[3], returning(Unit)),
            returning(Unit)
        )
        (1..3).forEach { engine.ownAbort("own-$it") }
        runCurrent()
        engine.store.seed(
            earlierRecord("a", status = FAILED, delivered = true, uploadId = "cleanup-1"),
            earlierRecord("b", status = FAILED, delivered = true, uploadId = "cleanup-2")
        )

        // When: the cleanup starts while the three run
        engine.startCleanup()
        advanceUntilIdle()

        // Then: only one of its aborts went, so four are in flight
        engine.transport.abortsSent shouldBe listOf("own-1", "own-2", "own-3", "cleanup-1")
        engine.coordinator.snapshot().cleanup.queuedAborts shouldBe listOf("cleanup-2")

        // When: another transfer asks for its abort, and then the cleanup's first ends
        engine.ownAbort("own-4")
        advanceUntilIdle()
        val whileFull = engine.transport.abortsSent.size
        firstCleanup.complete(Unit)
        advanceUntilIdle()

        // Then: the transfer's own went first, and the cleanup's second once another place was free
        whileFull shouldBe 4
        engine.transport.abortsSent shouldBe listOf("own-1", "own-2", "own-3", "cleanup-1", "own-4")
        own[0].complete(Unit)
        advanceUntilIdle()
        engine.transport.abortsSent shouldBe listOf("own-1", "own-2", "own-3", "cleanup-1", "own-4", "cleanup-2")
        own.forEach { it.complete(Unit) }
        advanceUntilIdle()
        engine.transport.mostConcurrent shouldBe 4
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `records of one upload send one abort, and each settles by its answer`() = engineTest { engine ->
        // Given: a delivered and an undelivered record of one upload
        engine.store.seed(
            earlierRecord("delivered", status = FAILED, delivered = true, uploadId = "mpu-1"),
            earlierRecord("undelivered", status = CANCELLED, ageMs = days(1), uploadId = "mpu-1")
        )
        engine.transport.script(ABORT, returning(Unit))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: one abort (T4); the delivered record went, the other lost its upload ID
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.writes shouldBe listOf("delete-all delivered", "upsert undelivered 4 cancelled")
    }

    @Test
    fun `a record whose upload a transfer's own abort has in flight waits for that abort's answer`() =
        engineTest { engine ->
            // Given: a transfer here whose abort of mpu-1 S3 holds, and a delivered record of the same upload
            val held = CompletableDeferred<Unit>()
            engine.transport.script(ABORT, waitsFor(held, returning(Unit)))
            engine.ownAbort("mpu-1")
            runCurrent()
            engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))

            // When: the cleanup starts, and then the transfer's abort clears
            engine.startCleanup()
            advanceUntilIdle()
            val waiting = engine.coordinator.snapshot().cleanup
            held.complete(Unit)
            advanceUntilIdle()

            // Then: no second abort was sent (T4), and the record went by that abort's answer; the skipped abort gave
            // back the user it took as it was queued
            waiting.waitingAborts shouldBe setOf("mpu-1")
            waiting.queuedAborts.shouldBeEmpty()
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            engine.store.writes shouldBe listOf("delete-all record")
            engine.context.userCount shouldBe 0
        }

    @Test
    fun `a queued abort whose records a transfer's own abort settled meanwhile is never sent`() = engineTest { engine ->
        // Given: three aborts of transfers here and a fourth, of mpu-1, filling the 4 places, each held by S3, then a
        // delivered record of mpu-1, whose abort the cleanup queues behind them
        val held = (1..3).map { CompletableDeferred<Unit>() }
        val own = CompletableDeferred<Unit>()
        engine.transport.script(
            ABORT,
            *held.map { waitsFor(it, returning(Unit)) }.toTypedArray(),
            waitsFor(own, returning(Unit))
        )
        (1..3).forEach { engine.ownAbort("other-$it") }
        engine.ownAbort("mpu-1")
        runCurrent()
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        engine.startCleanup()
        advanceUntilIdle()
        val queued = engine.coordinator.snapshot().cleanup.queuedAborts

        // When: the transfer's own abort of mpu-1 clears first, then the others
        own.complete(Unit)
        advanceUntilIdle()
        held.forEach { it.complete(Unit) }
        advanceUntilIdle()

        // Then: that answer settled the record, so the cleanup's queued abort of mpu-1 was dropped, never sent (T4),
        // giving back the user it took as it was queued
        queued shouldBe listOf("mpu-1")
        engine.transport.abortsSent.count { it == "mpu-1" } shouldBe 1
        engine.store.writes shouldBe listOf("delete-all record")
        engine.coordinator.snapshot().cleanup.queuedAborts.shouldBeEmpty()
        engine.context.userCount shouldBe 0
    }

    @Test
    fun `a transfer's own abort of an upload the cleanup is aborting isn't sent again`() = engineTest { engine ->
        // Given: a delivered record of mpu-1, whose abort, the cleanup's, S3 holds
        val answer = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answer, returning(Unit)))
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        engine.startCleanup()
        advanceUntilIdle()

        // When: a transfer here asks for the abort of mpu-1 too, and then S3 clears the cleanup's
        engine.ownAbort("mpu-1")
        advanceUntilIdle()
        val whileInFlight = engine.coordinator.snapshot()
        answer.complete(Unit)
        advanceUntilIdle()

        // Then: one AbortMultipartUpload of the upload was sent (T4), and its answer settled the record
        whileInFlight.abortsRunning shouldBe 1
        whileInFlight.parkedAborts shouldBe 0
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.writes shouldBe listOf("delete-all record")
    }

    @Test
    fun `the cleanup's aborts behind a closed gate poll the importance, and go once an FGS opens it`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached process, so a closed gate, whose monitors read its importance, and a delivered record
            // still to be aborted
            val importance = Importance()
            val monitors = testPlatformMonitors(CoroutineScope(StandardTestDispatcher(testScheduler)), importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
                engine.transport.script(ABORT, returning(Unit))

                // When: the cleanup starts
                engine.startCleanup()
                runCurrent()

                // Then: its abort waits, and counts as parked work for the 30 s poll
                engine.coordinator.snapshot().run {
                    cleanup.queuedAborts shouldBe listOf("mpu-1")
                    importancePollAt shouldBe 30_000_000_000L
                }

                // When: the app starts its own FGS, and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll opened the gate, the abort was sent, its record went, and nothing waits to poll for
                engine.transport.abortsSent shouldBe listOf("mpu-1")
                engine.store.record("record").shouldBeNull()
                engine.coordinator.snapshot().importancePollAt.shouldBeNull()
            }
        }

    @Test
    fun `the cleanup's aborts wait while the gate is closed`() = engineTest(
        gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
    ) { engine ->
        // Given: a hidden process with no hold run, and a record still to be aborted
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        engine.transport.script(ABORT, returning(Unit))

        // When: the cleanup starts
        engine.startCleanup()
        advanceUntilIdle()

        // Then: nothing was sent (G1); the abort waits
        engine.transport.calls.shouldBeEmpty()
        engine.coordinator.snapshot().cleanup.queuedAborts shouldBe listOf("mpu-1")

        // When: the process becomes visible
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: it was sent, and the record went
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.record("record").shouldBeNull()
    }

    @Test
    fun `a kept result whose abort waited behind the gate past its 7 days goes once it clears, not kept`() =
        engineTest(gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }) { engine ->
            // Given: a hidden process with no hold run, and a cancelled multipart upload's result no list had, 6 days
            // old, kept for a list, whose abort waits behind the gate and S3 then clears
            engine.store.seed(earlierRecord("cancelled", status = CANCELLED, ageMs = days(6), uploadId = "mpu-1"))
            engine.transport.script(ABORT, returning(Unit))
            engine.startCleanup()
            runCurrent()
            val queued = engine.coordinator.snapshot().cleanup.queuedAborts
            val kept = engine.coordinator.snapshot().undelivered.map { it.id.value }

            // When: with the clock 2 days ahead and no re-run, the process becomes visible, so the abort goes
            engine.clock.wallOffsetMs = days(2)
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            runCurrent()

            // Then: the settle read the record 8 days old, so it went with its kept entry, as a stale result does,
            // rather than lose its upload ID and stay
            queued shouldBe listOf("mpu-1")
            kept shouldBe listOf("cancelled")
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            engine.store.writes shouldBe listOf("delete-all cancelled")
            engine.coordinator.snapshot().undelivered.shouldBeEmpty()
        }

    /**
     * A cleanup abort holds a user of its context from its launch until its answer, so a closed client's SDK clients
     * never close under it (§5.16).
     *
     * - Given: a record still to be aborted, whose abort S3 holds
     * - When:
     *    - the cleanup starts, then S3 answers
     * - Then:
     *    - the abort held two users, its run's and its try's, while in flight, and none once answered
     */
    @Test
    fun `a cleanup abort holds a user of its context until its answer`() = engineTest { engine ->
        // Given: a record still to be aborted, whose abort S3 holds
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        val answer = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answer, returning(Unit)))

        // When: the cleanup starts
        engine.startCleanup()
        advanceUntilIdle()
        val during = engine.context.userCount
        answer.complete(Unit)
        advanceUntilIdle()

        // Then: two users while it ran, none after
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        during shouldBe engine.context.userCount + 2
        engine.store.record("record").shouldBeNull()
    }

    /**
     * A cleanup abort queued behind a closed gate whose client closed meanwhile is still sent with that client's
     * context, as Swift's queued abort is: its user, taken as it was queued, keeps the context's SDK clients open.
     *
     * - Given: a hidden process with no hold run, and a delivered record still to be aborted
     * - When:
     *    - the cleanup starts, its client closes, then the process becomes visible
     * - Then:
     *    - the queued abort held a user; the abort was sent with the closed client's context, and the record went
     */
    @Test
    fun `a cleanup abort queued for a client that closed meanwhile is sent with that client's context`() = engineTest(
        gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
    ) { engine ->
        // Given: a hidden process with no hold run, and a delivered record still to be aborted
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        engine.transport.script(ABORT, returning(Unit))

        // When: the cleanup starts, its client closes, then the process becomes visible
        engine.startCleanup()
        advanceUntilIdle()
        engine.context.close() shouldBe true
        val whileQueued = engine.context.userCount
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: the queued abort held a user; it was sent with that context, and its record went
        whileQueued shouldBe 1
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.transportContexts.single() shouldBe engine.context
        engine.coordinator.snapshot().cleanup.run {
            queuedAborts.shouldBeEmpty()
            waitingAborts.shouldBeEmpty()
        }
        engine.store.writes shouldBe listOf("delete-all record")
        engine.context.userCount shouldBe 0
    }

    /**
     * A closed client's SDK clients close only once the cleanup abort queued with its context has been sent and
     * answered (§5.16).
     *
     * - Given: a hidden process with no hold run, a delivered record still to be aborted, whose abort S3 holds, and a
     *   client context whose root copy a mock counts the closes of
     * - When:
     *    - the cleanup starts with that context, its client closes, the process becomes visible, then S3 answers
     * - Then:
     *    - nothing is closed while the abort is queued or in flight; the root copy closes once after its answer
     */
    @Test
    fun `a closed client's SDK clients close only once its queued cleanup abort has ended`() = engineTest(
        gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
    ) { engine ->
        // Given: a hidden process, a record still to be aborted, whose abort S3 holds, and a counted context
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        val answer = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answer, returning(Unit)))
        val root = mockk<S3Client>(relaxed = true)
        val context = countedContext(root, engine)

        // When: the cleanup starts with that context, and its client closes
        engine.startCleanup(context)
        advanceUntilIdle()
        context.close() shouldBe true
        advanceUntilIdle()

        // Then: the queued abort's user keeps the SDK clients open
        context.userCount shouldBe 1
        verify(exactly = 0) { root.close() }

        // When: the process becomes visible, so the abort is sent and held
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: its run's and its try's users keep them open
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        context.userCount shouldBe 2
        verify(exactly = 0) { root.close() }

        // When: S3 answers
        answer.complete(Unit)
        advanceUntilIdle()

        // Then: the last users went back, so the root copy closed once
        context.userCount shouldBe 0
        verify(exactly = 1) { root.close() }
        engine.store.record("record").shouldBeNull()
    }

    /**
     * A cleanup abort still queued as its coordinator shuts down gives back its user, so a closed client's SDK clients
     * close.
     *
     * - Given: a hidden process, a delivered record still to be aborted, and a counted client context, closed once the
     *   cleanup queued the abort
     * - When:
     *    - the runtime shuts down
     * - Then:
     *    - nothing was sent, no user holds the context, and the root copy closed once
     */
    @Test
    fun `a queued cleanup abort gives its user back as its coordinator shuts down`() = runTest(timeout = 10.seconds) {
        stopsWithQueuedAbort { it.runtime.shutdownForTests() }
    }

    /**
     * A cleanup abort still queued as its coordinator is killed gives back its user, as at a shutdown.
     *
     * - Given: as at a shutdown
     * - When:
     *    - the runtime is killed, as a process death would
     * - Then:
     *    - nothing was sent, no user holds the context, and the root copy closed once
     */
    @Test
    fun `a queued cleanup abort gives its user back as its coordinator is killed`() = runTest(timeout = 10.seconds) {
        stopsWithQueuedAbort { it.runtime.killForTests() }
    }

    // Queues a cleanup abort behind a closed gate with a counted context, closes it, stops the runtime with [stop], and
    // checks that the queued abort's user went back.
    private suspend fun TestScope.stopsWithQueuedAbort(stop: suspend (EngineHarness) -> Unit) {
        // Given: a hidden process, a record still to be aborted, and a counted context, closed once the abort queued
        val engine = EngineHarness(
            testScheduler,
            gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
        )
        engine.store.seed(earlierRecord("record", status = FAILED, delivered = true, uploadId = "mpu-1"))
        val root = mockk<S3Client>(relaxed = true)
        val context = countedContext(root, engine)
        engine.startCleanup(context)
        advanceUntilIdle()
        context.close() shouldBe true
        advanceUntilIdle()
        val queued = engine.coordinator.snapshot().cleanup.queuedAborts
        val whileQueued = context.userCount

        // When
        stop(engine)
        advanceUntilIdle()

        // Then: nothing was sent, and the queued abort's user went back, the last, so the root copy closed once
        queued shouldBe listOf("mpu-1")
        whileQueued shouldBe 1
        engine.transport.calls.shouldBeEmpty()
        context.userCount shouldBe 0
        verify(exactly = 1) { root.close() }
        engine.checkEnd()
    }

    // A client context whose root copy [root] counts the closes of, closing on [engine]'s lane.
    private fun countedContext(root: S3Client, engine: EngineHarness) = ServiceContext(
        settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
        identityIdProvider = null,
        clients = SdkClientCache(root, testConfiguration.region),
        closeOn = engine.dispatcher,
        logger = RecordingLogger()
    )

    @Test
    fun `a completed multipart upload is not aborted, though its record keeps its upload ID`() = engineTest { engine ->
        // Given: a completed multipart upload's result, its upload ID kept
        engine.store.seed(earlierRecord("completed", status = COMPLETED, ageMs = days(1), uploadId = "mpu-1"))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: nothing was sent or written
        engine.transport.calls.shouldBeEmpty()
        engine.store.writes.shouldBeEmpty()
    }

    private companion object {
        val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    }
}
