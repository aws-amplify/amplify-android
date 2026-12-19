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

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.DOWNLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.store.queryLong
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.TestDriver
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.construct
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.into
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.partial
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.withConnection
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Startup cleanup after a process death (§5.22, §7 rule 6): what a killed process leaves in the scope's real SQLite
 * file and staging directory, repaired by the next process's cleanup, which its client's construction starts for the
 * two crash windows (an owed abort, a staged file), as recovery does (RestartRecoveryTest).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupRestartTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    // Writes [records] into the scope's store file in [directory], as an earlier process did, and lets go of it.
    private suspend fun seed(directory: File, vararg records: TransferRecord) {
        val store = sqliteStore(directory)
        try {
            records.forEach { store.upsert(it) }
        } finally {
            store.close()
        }
    }

    // What the scope's store file in [directory] holds now, unsettled.
    private suspend fun stored(directory: File): List<TransferRecord> {
        val store = sqliteStore(directory)
        try {
            return store.load().map { it.record }
        } finally {
            store.close()
        }
    }

    @Test
    fun `an abort a killed process owed is sent by the next one, and its record leaves the file`() =
        runTest(timeout = 50.seconds) {
            // Given: a delivered record of a cancelled multipart upload, its process killed before the abort went, and
            // a failed one whose abort the next process's first try fails
            val directory = folder.newFolder()
            seed(
                directory,
                earlierRecord("cancelled", status = CANCELLED, delivered = true, uploadId = "mpu-1"),
                earlierRecord("failed", status = FAILED, delivered = true, ageMs = days(1), uploadId = "mpu-2")
            )
            val harness = ProcessDeathHarness(directory, testScheduler)

            // When: the next process's client construction, whose warm start finds the store's file and loads it,
            // starts the cleanup, and the process is killed after it
            val second = harness.start()
            second.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")), returning(Unit))
            second.construct()
            advanceUntilIdle()
            harness.kill(second)

            // And: a third process's construction tries again
            val third = harness.start()
            third.transport.script(ABORT, returning(Unit))
            third.construct()
            advanceUntilIdle()
            harness.killAll()

            // Then: the second process cleared the first, oldest first, with its client's context, and kept the
            // other, which the third cleared
            second.transport.abortsSent shouldBe listOf("mpu-2", "mpu-1")
            second.transportContexts shouldBe listOf(second.context, second.context)
            third.transport.abortsSent shouldBe listOf("mpu-2")
            stored(directory).shouldBeEmpty()
        }

    @Test
    fun `a staged file a process killed while staging left, with no record, is swept by the next one`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process killed while staging, its store opened by a need, as an uploadData's submit opens
            // it. The harness's kill cancels the staging, which deletes its own file, so the file a real death leaves
            // is planted after the kill, with no record (§5.22)
            val directory = folder.newFolder()
            val harness = ProcessDeathHarness(directory, testScheduler)
            val first = harness.start()
            first.coordinator.listTransfers(first.context).shouldBeSuccess().data.shouldBeEmpty()
            harness.kill(first)
            val staging = harness.location().stagingDirectory.apply { mkdirs() }
            val staged = File(staging, "${TransferId.random().value}.data").apply { writeBytes(ByteArray(8)) }
            staged.exists().shouldBeTrue()

            // When: the next process's client construction, whose warm start finds the store's file and loads it,
            // starts the cleanup
            val second = harness.start()
            second.construct()
            advanceUntilIdle()
            harness.killAll()

            // Then: the file is gone, and the store's own files stay beside the staging directory
            staged.exists().shouldBeFalse()
            harness.location().storeFile.exists().shouldBeTrue()
            harness.location().lockFile.exists().shouldBeTrue()
        }

    @Test
    fun `a thousand results no list had for 8 days leave the file in one transaction`() =
        runTest(timeout = 50.seconds) {
            // Given: an earlier process's thousand results, each last written 8 days ago, and a next process whose
            // store's driver counts the transactions begun
            val directory = folder.newFolder()
            seed(
                directory,
                *(1..1_000).map { earlierRecord("result-$it", status = COMPLETED, ageMs = days(8)) }.toTypedArray()
            )
            val harness = ProcessDeathHarness(directory, testScheduler)
            val driver = TestDriver()
            val process = harness.start(driver = driver)
            process.coordinator.warmStart()
            advanceUntilIdle()
            var transactions = 0
            driver.failing = { sql ->
                if (sql == "BEGIN IMMEDIATE") transactions += 1
                null
            }

            // When: a client's context, bound once the store is read, starts the cleanup
            process.coordinator.bind(process.context)
            advanceUntilIdle()
            val begun = transactions
            harness.killAll()

            // Then: all thousand deletes went in one transaction, each leaving a tombstone, read before a store's open
            // purges them, and the file holds no record
            begun shouldBe 1
            withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM tombstones") } shouldBe
                1_000
            stored(directory).shouldBeEmpty()
        }

    @Test
    fun `a cancelled download's partial that a killed process left is deleted by the next one, its result kept`() =
        runTest(timeout = 50.seconds) {
            // Given: a cancelled download whose process was killed between its terminal record and its partial's
            // delete, which a cancel writes in that order (§5.15)
            val directory = folder.newFolder()
            val download = earlierRecord("download", kind = DOWNLOAD_FILE, status = CANCELLED, ageMs = days(1))
                .into(File(folder.newFolder(), "video.mp4"))
            download.partial.writeBytes(ByteArray(100))
            seed(directory, download)
            val harness = ProcessDeathHarness(directory, testScheduler)

            // When
            val process = harness.start()
            process.startCleanup()
            advanceUntilIdle()
            harness.killAll()

            // Then: the partial is gone, and the result waits for a list
            download.partial.exists().shouldBeFalse()
            stored(directory).single().run {
                id shouldBe download.id
                uploadId.shouldBeNull()
                revision shouldBe 3
            }
        }
}
