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
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_DATA
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.PAUSED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.WAITING
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.record
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.withSource
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Startup cleanup's sweep of the scope's staging directory (§5.18, G9): on the lock holder only, each entry but a
 * transfer's here is deleted, unparseable names and kept results' copies included, and a stale record's copy goes
 * after its failed record; and the staged files' names.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupSweepTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    // The scopes' files, and [scope]'s staging directory there, made.
    private val files: File by lazy { folder.newFolder("amplify-s3") }

    private fun staging(scope: com.amplifyframework.storage.s3.client.internal.registry.ScopeKey = photos) =
        TransferStoreLocation(files, scope.hash16).stagingDirectory.apply { mkdirs() }

    // An entry of [directory] named [name]: a file of eight bytes.
    private fun entry(directory: File, name: String) = File(directory, name).apply { writeBytes(ByteArray(8)) }

    // A waiting upload last written 8 days ago, which reattach rebuilds, then fails as stale, naming staged copy
    // [name]: an uploadFile record stands in for an uploadData one.
    private fun staleUpload(id: String, name: String) = earlierRecord(id, status = WAITING, ageMs = days(8))
        .withSource(entry(folder.newFolder(), "photo.jpg"))
        .copy(stagedName = name)

    // A transfer here, unfinished, which an earlier staging of its own may have left a file for.
    private fun live(engine: com.amplifyframework.storage.s3.client.support.EngineHarness): TransferId {
        val machine = ScriptedMachine { emptyList() }
        engine.submit(machine, machine.id)
        return machine.id
    }

    @Test
    fun `the sweep deletes only what no transfer needs`() = engineTest(
        directory = files
    ) { engine ->
        // Given: a live transfer's file; a store holding a paused upload, rebuilt, a completed upload no handle got, a
        // delivered cancelled multipart upload whose abort S3 fails, and an uploadData upload this version can't
        // resume, each with a file named for it; files of no transfer, names no staging makes, an empty directory,
        // one with a file, a link to a file outside and a link to a directory outside, and a link to that directory
        // inside the one with a file
        val directory = staging()
        val outside = folder.newFolder("outside")
        val outsideFile = entry(outside, "keep.bin")
        val photo = entry(folder.newFolder(), "photo.jpg")
        val liveId = live(engine)
        val liveFile = entry(directory, "${liveId.value}.data")
        engine.store.seed(
            earlierRecord("paused", status = PAUSED).withSource(photo),
            earlierRecord("finished", status = COMPLETED, ageMs = days(1)),
            earlierRecord("aborting", status = CANCELLED, delivered = true, uploadId = "mpu-1"),
            earlierRecord("unresumable", kind = UPLOAD_DATA).copy(stagedName = "unresumable.data")
        )
        engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))
        val pausedFile = entry(directory, "paused.data")
        val orphans = listOf(
            "finished.data",
            "aborting.data",
            "unresumable.data",
            "${TransferId.random().value}.data",
            "notes.txt",
            ".hidden",
            ".data",
            "abc%2d.data",
            "%41bc.data"
        ).map { entry(directory, it) }
        val empty = File(directory, "empty").apply { mkdir() }
        val full = File(directory, "full").apply { mkdir() }
        entry(full, "inner.bin")
        Files.createSymbolicLink(File(full, "inner-link").toPath(), outside.toPath())
        val fileLink = Files.createSymbolicLink(File(directory, "file-link").toPath(), outsideFile.toPath())
        val directoryLink = Files.createSymbolicLink(File(directory, "directory-link").toPath(), outside.toPath())

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: only the live transfer's and the paused upload's files stay: a result kept for a list needs none, as
        // Swift's c0081c215 has it, nor a record that only waits for its abort, nor one reattach failed; every other
        // entry went, the directory with a file and its link too, as Swift removes any entry; each link went itself,
        // never what it points to (Swift's testTheSweepDeletesOnlyWhatNoTransferNeeds)
        liveFile.exists().shouldBeTrue()
        pausedFile.exists().shouldBeTrue()
        orphans.forEach { withClue(it.name) { it.exists().shouldBeFalse() } }
        empty.exists().shouldBeFalse()
        full.exists().shouldBeFalse()
        Files.exists(fileLink, LinkOption.NOFOLLOW_LINKS).shouldBeFalse()
        Files.exists(directoryLink, LinkOption.NOFOLLOW_LINKS).shouldBeFalse()
        outsideFile.exists().shouldBeTrue()
        outside.list()?.toSet() shouldBe setOf("keep.bin")
        val messages = engine.logger.messages.map { it.second }
        messages shouldContain
            "Transfer coordinator ${photos.hash16} deletes 12 of the 14 entries of its staging directory, which no " +
            "transfer needs."
        messages.filter { it.contains("could not delete") }.shouldBeEmpty()
    }

    @Test
    fun `the sweep leaves the files of another process's coordinator, so a memory-only store sweeps nothing`() =
        engineTest(
            store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)),
            directory = files
        ) { engine ->
            // Given: files another process, which holds the scope's lock, may be staging
            val orphan = entry(staging(), "${TransferId.random().value}.data")

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: they stay (G9)
            orphan.exists().shouldBeTrue()
        }

    @Test
    fun `the sweep leaves another bucket's staging directory alone`() = engineTest(directory = files) { engine ->
        // Given: a file of no transfer in this scope's directory and in another's
        val own = entry(staging(), "${TransferId.random().value}.data")
        val other = entry(staging(videos), "${TransferId.random().value}.data")

        // When: this scope's cleanup runs
        engine.startCleanup()
        advanceUntilIdle()

        // Then: only its own went
        own.exists().shouldBeFalse()
        other.exists().shouldBeTrue()
    }

    @Test
    fun `a transfer submitted during the sweep keeps its file, and no finished record keeps its copy`(): TestResult {
        // Given: a listing that answers only once a gate opens
        val listed = CompletableDeferred<Unit>()
        return engineTest(
            directory = files,
            runEffect = { request ->
                perform(request).also { if (request is EffectRequest.ListStaging) listed.await() }
            }
        ) { engine ->
            // And: a file of a transfer not yet submitted; the copies of a failed result kept for a list and of one 8
            // days old, which this run removes; and the copy of a waiting upload the read fails as stale
            val machine = ScriptedMachine { emptyList() }
            val file = entry(staging(), "${machine.id.value}.data")
            engine.store.seed(
                earlierRecord("kept", kind = UPLOAD_DATA, status = FAILED, ageMs = days(1))
                    .copy(stagedName = "kept-copy.data"),
                earlierRecord("old", kind = UPLOAD_DATA, status = FAILED, ageMs = days(8))
                    .copy(stagedName = "old-copy.data"),
                staleUpload("stale", "stale.data")
            )
            val copies = listOf("kept-copy.data", "old-copy.data", "stale.data").map { entry(staging(), it) }
            engine.startCleanup()
            runCurrent()

            // When: the transfer is submitted after the listing, before its answer
            engine.submit(machine, machine.id)
            runCurrent()
            listed.complete(Unit)
            advanceUntilIdle()

            // Then: the check, made once the listing came back, kept its file; every finished record's copy went, as
            // nothing reads them again (Swift's 625e0c008), and the stale one's after its failed record
            file.exists().shouldBeTrue()
            copies.forEach { withClue(it.name) { it.exists().shouldBeFalse() } }
            engine.store.record("stale").shouldNotBeNull().status shouldBe FAILED
        }
    }

    @Test
    fun `a finished record still to be aborted keeps no staged copy`() = engineTest(
        directory = files
    ) { engine ->
        // Given: a delivered cancelled multipart uploadData upload's record, written now, still to be aborted with
        // mpu-1, whose staged copy is in the staging directory, and S3 failing the abort with a 403 not retried
        val record = earlierRecord(
            "aborting",
            kind = UPLOAD_DATA,
            status = CANCELLED,
            delivered = true,
            uploadId = "mpu-1"
        ).copy(stagedName = "aborting.data")
        engine.store.seed(record)
        entry(staging(), "aborting.data")
        engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: the staging directory is empty; S3 got one abort of mpu-1; the store still holds the record,
        // unwritten, with mpu-1
        staging().list()?.toList().orEmpty().shouldBeEmpty()
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.writes.shouldBeEmpty()
        engine.store.stored.map { it.record } shouldBe listOf(record)
    }

    @Test
    fun `a stale record's staged copy goes in the same run, once its failed record is written`() =
        engineTest(directory = files) { engine ->
            // Given: a stale upload's record and its staged copy, and its failed record's write held
            engine.store.seed(staleUpload("stale", "stale.data"))
            val copy = entry(staging(), "stale.data")
            val written = CompletableDeferred<Unit>()
            engine.store.holding = { line -> written.takeIf { line == "upsert stale 4 failed" } }

            // When: the cleanup runs while that write is held
            engine.startCleanup()
            advanceUntilIdle()

            // Then: the run is done, and its sweep spared the copy, whose record isn't failed yet
            engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
            copy.exists().shouldBeTrue()

            // When: the write goes
            written.complete(Unit)
            advanceUntilIdle()

            // Then: the record is failed, and the copy went after it, in the same run: the store was read once
            engine.store.record("stale").shouldNotBeNull().status shouldBe FAILED
            copy.exists().shouldBeFalse()
            engine.store.log.count { it == "load" } shouldBe 1
        }

    @Test
    fun `a stale record naming another transfer's staged file never deletes it`() = engineTest(
        directory = files
    ) { engine ->
        // Given: a live transfer's staged file, and a stale upload's record that names it
        val liveFile = entry(staging(), "${live(engine).value}.data")
        engine.store.seed(staleUpload("misnamed", liveFile.name))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: the record failed as stale, and the file it names, which isn't its own, stays
        engine.store.record("misnamed").shouldNotBeNull().status shouldBe FAILED
        liveFile.exists().shouldBeTrue()
    }

    @Test
    fun `a persisted submit waiting for WorkManager's answer keeps its staged file`(): TestResult {
        // Given: WorkManager's probe, which answers only once a gate opens
        val probed = CompletableDeferred<Unit>()
        return engineTest(
            holds = true,
            directory = files,
            runEffect = { request ->
                if (request is EffectRequest.ProbeWorkManager) probed.await()
                perform(request)
            }
        ) { engine ->
            // And: a persisted transfer submitted while the probe is out, so it waits for its answer, which an earlier
            // staging of its own may have left a file for
            val machine = ScriptedMachine { emptyList() }
            val file = entry(staging(), "${machine.id.value}.data")
            engine.submit(machine, machine.id, persisted = true)
            runCurrent()

            // When: the cleanup runs while it waits
            engine.startCleanup()
            runCurrent()
            val waiting = engine.coordinator.snapshot()

            // Then: the sweep counted it a transfer here, and kept its file
            waiting.awaitingWorkManager shouldBe listOf(machine.id)
            waiting.cleanup.phase shouldBe "Done"
            file.exists().shouldBeTrue()
            probed.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `a staged file's name gives its transfer, and every other name gives none`() {
        // Given / When / Then: IDs of letters, digits and dashes are spelled as they are; others byte by byte from
        // their UTF-8, in upper-case hex
        stagedTransferId("2f1c7e1a-9b0e-4d55-9a9e-7c6f3b2a1d00.data") shouldBe
            TransferId("2f1c7e1a-9b0e-4d55-9a9e-7c6f3b2a1d00")
        stagedTransferId("a%2Fb%20c.data") shouldBe TransferId("a/b c")
        stagedTransferId("caf%C3%A9.data") shouldBe TransferId("café")
        // No suffix, the suffix alone, another suffix, a lower-case or short escape, an escaped unreserved character,
        // a character no staging writes, and bytes that aren't UTF-8.
        listOf(
            "abc",
            ".data",
            "abc.data.tmp",
            "abc%2f.data",
            "abc%2.data",
            "abc%.data",
            "%41bc.data",
            "a_b.data",
            "a.b.data",
            "%C3.data",
            "%FF%FE.data"
        ).forEach { name -> withClue(name) { stagedTransferId(name).shouldBeNull() } }
    }

    /**
     * The sweep reads back the name uploadData stages under, so no live transfer's copy is swept.
     *
     * - Given: random IDs, and IDs with characters uploadData encodes
     * - When:
     *    - each is named as uploadData stages it
     * - Then:
     *    - the name gives the ID back
     */
    @Test
    fun `the name uploadData stages under gives its transfer back`() {
        (List(5) { TransferId.random() } + listOf(TransferId("a/b c"), TransferId("café"), TransferId("x.y_z%")))
            .forEach { id -> withClue(id.value) { stagedTransferId(id.stagedFileName()) shouldBe id } }
    }
}
