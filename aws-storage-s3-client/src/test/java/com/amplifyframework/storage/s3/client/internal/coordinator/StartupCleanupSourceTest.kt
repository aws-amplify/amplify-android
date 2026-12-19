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

import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.DOWNLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.PAUSED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.WAITING
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.into
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.record
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.withSource
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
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
 * Startup cleanup's check of every rebuilt upload's file, a paused one's included (§5.18): by the inspector's identity
 * rule, never field by field, with the upload's own texts; a file it can't reach now is left to the upload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupSourceTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    // A file of ten bytes in a new folder.
    private fun file(name: String) = File(folder.newFolder(), name).apply { writeBytes(ByteArray(10)) }

    // The error [id]'s record was failed with, as the store holds it.
    private fun EngineHarness.failure(id: String) =
        store.record(id).shouldNotBeNull().also { it.status shouldBe FAILED }.lastError.shouldNotBeNull().toException()

    @Test
    fun `a paused or running upload whose file changed fails with the upload's own texts`() = engineTest { engine ->
        // Given: three paused uploads and a running one, rebuilt from their records, whose files then grew, got a new
        // modification time, and were replaced by a file of the same size and modification time, to the nanosecond,
        // and grew
        val grown = file("grown.jpg")
        val touched = file("touched.jpg")
        val replaced = file("replaced.jpg")
        val running = file("running.jpg")
        val replacedRecord = earlierRecord("replaced", status = PAUSED).withSource(replaced)
        engine.store.seed(
            earlierRecord("grown", status = PAUSED).withSource(grown),
            earlierRecord("touched", status = PAUSED).withSource(touched),
            replacedRecord,
            earlierRecord("running", status = IN_PROGRESS).withSource(running)
        )
        grown.appendBytes(ByteArray(1))
        touched.setLastModified(touched.lastModified() + 10_000)
        // Made while the original exists, so its inode is another, then renamed over it with the original's exact time.
        val replacement = File(replaced.parentFile, "replacement.jpg").apply { writeBytes(ByteArray(10)) }
        Files.setLastModifiedTime(replacement.toPath(), Files.getLastModifiedTime(replaced.toPath()))
        Files.move(replacement.toPath(), replaced.toPath(), StandardCopyOption.REPLACE_EXISTING)
        // So only the identity rule tells it apart: its size and modification time are the record's, its inode isn't.
        JvmFileInspector.attributes(replaced).shouldNotBeNull().run {
            size shouldBe replacedRecord.sourceSize
            mtimeNs shouldBe replacedRecord.sourceMtimeNs
            inode shouldNotBe replacedRecord.sourceInode
        }
        running.appendBytes(ByteArray(1))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: each failed with the changed file's texts, dated now: the paused ones by the check's verdict, as their
        // machines' Fail, at their next revision; the running one by its restart's own check, after its RESTARTED write
        // (PR 28), so the check counted only the paused ones
        listOf("grown", "touched", "replaced", "running").forEach { id ->
            withClue(id) {
                engine.store.record(id).shouldNotBeNull().run {
                    revision shouldBe if (id == "running") 5 else 4
                    updatedAtMs shouldBe EPOCH_MS
                }
                engine.failure(id).run {
                    shouldBeInstanceOf<AmplifyS3LocalFileException>()
                    message shouldBe UploadSourceErrors.changed().message
                    recoverySuggestion shouldBe UploadSourceErrors.changed().recoverySuggestion
                }
            }
        }
        engine.logger.messages.map { it.second } shouldContain "Transfer coordinator ${photos.hash16} found 3 " +
            "unfinished uploads of its store whose local file is missing or changed."
    }

    @Test
    fun `a loaded upload whose file is missing, a directory or not a regular file fails with the upload's own texts`():
        TestResult {
        val missing = file("missing.jpg")
        val directory = file("directory.jpg")
        val pipe = file("pipe.jpg")
        // A FIFO, as the JVM can't make one: the inspector reads it with a named pipe's type.
        val inspector = object : FileInspector by JvmFileInspector {
            override fun attributes(file: File): SourceIdentity? =
                JvmFileInspector.attributes(file)?.let { if (file == pipe) it.copy(mode = 0x1180) else it }
        }
        return engineTest(inspector = inspector) { engine ->
            // Given: a waiting upload whose file is deleted, a running one whose file's folder is now a file, and two
            // paused ones, a directory in one's file's place and a named pipe in the other's
            val underAFile = file("folder.jpg")
            engine.store.seed(
                earlierRecord("missing", status = WAITING).withSource(missing),
                earlierRecord("under-a-file", status = IN_PROGRESS).withSource(underAFile),
                earlierRecord("directory", status = PAUSED).withSource(directory),
                earlierRecord("pipe", status = PAUSED).withSource(pipe)
            )
            missing.delete()
            underAFile.parentFile.deleteRecursively()
            underAFile.parentFile.writeBytes(ByteArray(10))
            directory.delete()
            directory.mkdir()

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: each failed with the text the upload's own inspection gives it, ENOTDIR as missing
            engine.failure("missing").message shouldBe UploadSourceErrors.missing().message
            engine.failure("under-a-file").message shouldBe UploadSourceErrors.missing().message
            engine.failure("directory").message shouldBe UploadSourceErrors.directory().message
            engine.failure("pipe").message shouldBe UploadSourceErrors.notRegular().message
        }
    }

    @Test
    fun `the check fails an unpaused upload's missing file, under a file too, but leaves a paused one's`() {
        // Given: a file as an upload saved it, then deleted, and a path whose folder is now a regular file
        val local = file("photo.jpg")
        val stored = JvmFileInspector.attributes(local).shouldNotBeNull()
        local.delete()
        val underAFile = File(file("folder.jpg"), "photo.jpg")

        // When: each is checked for an upload that isn't paused, and the deleted one for a paused upload
        val missing = CheckedSource(TransferId("missing"), local, stored, waitsForResume = false)
        val enotdir = CheckedSource(TransferId("enotdir"), underAFile, stored, waitsForResume = false)
        val paused = CheckedSource(TransferId("paused"), local, stored, waitsForResume = true)

        // Then: the check itself fails the first two with the missing file's texts, and leaves the paused one's to its
        // resume
        missing.check(JvmFileInspector).shouldNotBeNull().error.message shouldBe UploadSourceErrors.missing().message
        enotdir.check(JvmFileInspector).shouldNotBeNull().error.message shouldBe UploadSourceErrors.missing().message
        paused.check(JvmFileInspector).shouldBeNull()
    }

    @Test
    fun `a running upload whose file only the check finds gone fails with the missing file's texts`(): TestResult {
        // An inspector whose stat finds the file gone while the restart's own inspection still reads it, so only the
        // check's verdict can fail the upload
        val local = file("photo.jpg")
        val inspector = object : FileInspector by JvmFileInspector {
            override fun attributes(file: File): SourceIdentity? =
                if (file == local) null else JvmFileInspector.attributes(file)
        }
        return engineTest(inspector = inspector) { engine ->
            // Given: an upload saved waiting, whose PutObject S3 would take
            engine.store.seed(earlierRecord("upload-1", status = WAITING).withSource(local))
            engine.transport.script(PUT, putSucceeds())

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: the check's verdict failed it as missing, and the check counted it
            engine.failure("upload-1").message shouldBe UploadSourceErrors.missing().message
            engine.logger.messages.map { it.second } shouldContain "Transfer coordinator ${photos.hash16} found 1 " +
                "unfinished uploads of its store whose local file is missing or changed."
        }
    }

    @Test
    fun `the JVM's inspector finds nothing under a file in a folder's place, as the device's ENOTDIR does`() {
        // Given: a path whose folder is a regular file
        val underAFile = File(file("folder.jpg"), "photo.jpg")

        // When / Then: attributes finds nothing there, and inspect fails it as missing, as AndroidFileInspector does
        JvmFileInspector.attributes(underAFile).shouldBeNull()
        JvmFileInspector.attributes(File(underAFile, "deeper.jpg")).shouldBeNull()
        shouldThrow<AmplifyS3LocalFileException> { JvmFileInspector.inspect(underAFile) }.message shouldBe
            UploadSourceErrors.missing().message
    }

    @Test
    fun `a paused upload whose file is missing waits for its resume`(): TestResult {
        // An SD card or USB drive that isn't mounted until the test mounts it: its files read as missing meanwhile. A
        // move away and back would change the file's ctime, which its identity holds.
        val mounted = AtomicBoolean(false)
        val inspector = object : FileInspector by JvmFileInspector {
            override fun inspect(file: File): SourceIdentity =
                if (mounted.get()) JvmFileInspector.inspect(file) else throw UploadSourceErrors.missing()

            override fun attributes(file: File): SourceIdentity? =
                if (mounted.get()) JvmFileInspector.attributes(file) else null
        }
        return engineTest(inspector = inspector) { engine ->
            // Given: an upload saved paused, whose file is on that volume, and a PutObject S3 confirms
            val local = file("photo.jpg")
            engine.store.seed(earlierRecord("upload-1", status = PAUSED).withSource(local))
            engine.transport.script(PUT, putSucceeds())

            // When: the transfers are listed
            val listed = engine.list()
            advanceUntilIdle()

            // Then: it is listed paused, and nothing was sent or written
            val operation = listed.single().upload()
            operation.state shouldBe S3TransferState.PAUSED
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()

            // When: the volume is mounted again, and the upload resumed
            mounted.set(true)
            operation.resume()
            advanceUntilIdle()

            // Then: it completed with one PutObject (Swift's testAPausedUploadWhoseFileIsMissingWaitsForItsResume, of a
            // single-part upload; its multipart half isn't ported)
            operation.result().shouldBeSuccess()
            engine.transport.calls.map { it.operation } shouldBe listOf(PUT)
        }
    }

    @Test
    fun `a paused upload whose file is still missing at its resume fails`() = engineTest { engine ->
        // Given: an upload saved paused, whose file is gone since
        val local = file("photo.jpg")
        engine.store.seed(earlierRecord("upload-1", status = PAUSED).withSource(local))
        local.delete()

        // When: the transfers are listed, and the upload resumed
        val listed = engine.list()
        advanceUntilIdle()
        val operation = listed.single().upload()
        val shown = operation.state
        val writes = engine.store.writes
        operation.resume()
        advanceUntilIdle()

        // Then: it was listed paused, with no write; the resume failed it naming a missing file, and nothing was sent
        // (Swift's testAPausedUploadWhoseFileIsStillMissingAtItsResumeFails, of a single-part upload)
        shown shouldBe S3TransferState.PAUSED
        writes.shouldBeEmpty()
        operation.result().shouldBeFailure().error.run {
            shouldBeInstanceOf<AmplifyS3LocalFileException>()
            message shouldBe UploadSourceErrors.missing().message
        }
        engine.transport.calls.shouldBeEmpty()
    }

    @Test
    fun `an upload whose file can't be opened now fails only if it changed, nor one it can't reach`(): TestResult {
        val same = file("same.jpg")
        val locked = file("locked.jpg")
        val unreachable = file("unreachable.jpg")
        // A file whose folder the app may not search: its attributes can't be read now.
        val inspector = object : FileInspector by JvmFileInspector {
            override fun attributes(file: File): SourceIdentity? =
                if (file == unreachable) throw UploadSourceErrors.unreadable() else JvmFileInspector.attributes(file)
        }
        return engineTest(inspector = inspector) { engine ->
            // Given: paused uploads of an unchanged file, of one the app can't read, as it was when its upload saved
            // it, and of one that grew but can't be reached now
            locked.setReadable(false)
            engine.store.seed(
                earlierRecord("same", status = PAUSED).withSource(same),
                earlierRecord("locked", status = PAUSED).withSource(locked),
                earlierRecord("unreachable", status = PAUSED).withSource(unreachable)
            )
            unreachable.appendBytes(ByteArray(1))

            // When
            engine.startCleanup()
            advanceUntilIdle()

            // Then: none was written: the check opens nothing, and the upload's own check meets the rest
            engine.store.writes.shouldBeEmpty()
            locked.setReadable(true)
        }
    }

    @Test
    fun `a download and a finished upload are never checked`() = engineTest { engine ->
        // Given: a paused download that saved a whole identity, and a completed upload, each of a file that grew since,
        // which a check fails, paused or not
        val grown = file("grown.jpg")
        engine.store.seed(
            earlierRecord("download", kind = DOWNLOAD_FILE, status = PAUSED).withSource(grown).into(grown),
            earlierRecord("completed", status = COMPLETED).withSource(grown)
        )
        grown.appendBytes(ByteArray(1))

        // When
        engine.startCleanup()
        advanceUntilIdle()

        // Then: none was written, and the check had nothing to check
        engine.store.writes.shouldBeEmpty()
        engine.logger.messages.map { it.second } shouldContain "Transfer coordinator ${photos.hash16} starts its " +
            "cleanup: 0 finished transfers' multipart uploads to abort, 0 finished transfers no list had for more " +
            "than 7 days to remove, and 0 uploads' local files to check."
    }

    @Test
    fun `an upload that ends while its file is checked is not counted`(): TestResult {
        // Given: a check that answers only once a gate opens
        val checked = CompletableDeferred<Unit>()
        return engineTest(
            runEffect = { request ->
                perform(request).also { if (request is EffectRequest.CheckSources) checked.await() }
            }
        ) { engine ->
            // And: two paused uploads, rebuilt from their records, whose files grew
            val grown = file("grown.jpg")
            val cancelled = file("cancelled.jpg")
            engine.store.seed(
                earlierRecord("grown", status = PAUSED).withSource(grown),
                earlierRecord("cancelled", status = PAUSED).withSource(cancelled)
            )
            grown.appendBytes(ByteArray(1))
            cancelled.appendBytes(ByteArray(1))
            engine.startCleanup()
            runCurrent()

            // When: one is cancelled, and gone, while the check runs, and then the check answers
            engine.coordinator.control.send(TransferId("cancelled"), TransferCommand.CANCEL)
            runCurrent()
            checked.complete(Unit)
            advanceUntilIdle()

            // Then: the other got the changed file's verdict, as its machine's Fail, as Swift's `.fail` gives it; the
            // cancelled one kept its cancel, and the check counted only the one it failed (Swift's
            // testAnUploadThatEndsWhileItsFileIsCheckedIsNotCounted)
            engine.failure("grown").message shouldBe UploadSourceErrors.changed().message
            engine.store.record("cancelled").shouldNotBeNull().status shouldBe CANCELLED
            engine.logger.messages.map { it.second } shouldContain "Transfer coordinator ${photos.hash16} found 1 " +
                "unfinished uploads of its store whose local file is missing or changed."
        }
    }

    @Test
    fun `a list hands out an upload as it stood while its file is checked, and the check then fails it`(): TestResult {
        // Given: a check that answers only once the test lets it
        val checked = CompletableDeferred<Unit>()
        return engineTest(
            runEffect = { request ->
                perform(request).also { if (request is EffectRequest.CheckSources) checked.await() }
            }
        ) { engine ->
            // And: an upload saved paused, whose file grew since
            val local = file("photo.jpg")
            engine.store.seed(earlierRecord("upload-1", status = PAUSED).withSource(local))
            local.appendBytes(ByteArray(1))

            // When: the transfers are listed, whose bind starts the cleanup, and then the check answers
            val operation = engine.list().single().upload()
            val shown = operation.state
            checked.complete(Unit)
            advanceUntilIdle()

            // Then: the list handed it out paused, and its operation failed once its file was checked
            shown shouldBe S3TransferState.PAUSED
            operation.result().shouldBeFailure().error.message shouldBe UploadSourceErrors.changed().message
        }
    }

    private suspend fun EngineHarness.list(): List<S3Transfer> =
        coordinator.listTransfers(context).shouldBeSuccess().data

    private fun S3Transfer.upload(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation
}
