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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.Reattach
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.isTerminal
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Restart recovery on a device (§5.22, D50): an upload whose engine dies mid-PutObject, its first record saved and its
 * hold work gone, as a death before the hold's enqueue committed leaves them, resumes at the next client's construction
 * alone: that client's warm start loads the store, rebuilds the upload, binds its context and sends it again, with no
 * other call of the app's. The engine's death is `TransferRuntime.killForTests()`, in one process (§7 rule 7); a real
 * kill and relaunch is the manual procedure in "Testing on a device" in the client's README,
 * `aws-storage-s3-client/README.md`. Every object the test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class RestartRecoveryInstrumentationTest : S3DeviceTestBase() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "s3-client-recovery-${UUID.randomUUID()}")

    // Made for each attempt, since the retry rule runs this instance again after @After deleted it.
    @Before
    fun makeDirectory() {
        directory.mkdirs()
    }

    @After
    fun deleteFiles() {
        directory.deleteRecursively()
    }

    /**
     * An upload cut by its engine's death mid-PutObject, its first record saved, its scope's hold work then cancelled
     * and pruned and any engine its run built killed too, is sent again whole once a new client is built, whose
     * engine's own result for it is a success, with nothing else asked of that client; S3 then holds the whole file
     * under its key. A run whose upload completed before the death, as its handle or its record shows, is
     * inconclusive; one whose upload failed, or whose record the next engine could only fail, fails.
     */
    @Test
    fun aRecordWithoutHoldWorkResumesAtTheNextConstruction() = deviceTest {
        // Given: a 4 MiB file and a key under a new prefix, and a first client whose upload of it has started
        val first = IntegClients.client()
        val configuration = IntegClients.configuration
        val scope = ScopeKey.of(configuration.bucket, configuration.region)
        val prefix = TestPrefix.create()
        val key = prefix.key("recovered.bin")
        val data = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val local = File(directory, "recovered.bin").apply { writeBytes(data) }
        val workManager = WorkManager.getInstance(context)

        prefix.cleaningUp(first.s3Client, configuration.bucket) {
            val operation = first.uploadFile(S3Path.fromString(key), local)
            val id = TransferId(operation.transferId)
            try {
                operation.progress.first { it.state == S3TransferState.IN_PROGRESS || it.state.isTerminal }
                // Its first record is acknowledged, so the next engine finds it: the attempt doesn't wait for it.
                TransferRuntime.get(context).registry.coordinator(scope).quiesce()

                // When: the engine dies, as a process death ends it, its hold work goes, as a death before the enqueue
                // committed leaves none, and a new client is built, which is all the app does
                TransferRuntime.get(context).killForTests()
                // An upload that failed fails the test with its cause; one that completed can't show a resend.
                if (operation.state.isTerminal) operation.result().valueOrFail()
                assumeTrue("The upload completed before the engine died: inconclusive.", !operation.state.isTerminal)
                workManager.cancelUniqueWork(HoldWorkData.uniqueName(scope.hash16)).result.get()
                workManager.pruneWork().result.get()
                // A hold run that started after the kill may have loaded the store in its own runtime: it dies too.
                TransferRuntime.replaceProcessRuntimeForTests(null)?.killForTests()
                val next = IntegClients.client()

                // Then: its warm start built the bucket's coordinator, whose load rebuilt the saved upload and sent it
                // again, with a result of its own, and S3 holds the whole file under its key. A record that finished
                // failed, as one the next engine couldn't rebuild is, fails the test with its error.
                val coordinator = Await.firstOrNull {
                    TransferRuntime.get(context).registry.all.firstOrNull { it.scope == scope }
                }
                checkNotNull(coordinator) { "The new client's warm start built no coordinator for its bucket in 30 s." }
                // Its load answered first, so a record that finished before the death is among the undelivered ones.
                val loaded = Await.firstOrNull {
                    coordinator.snapshot().reattach.takeIf { it !is Reattach.Idle && it !is Reattach.Loading }
                }
                check(loaded is Reattach.Done) {
                    "The new client's warm start didn't load its bucket's store: $loaded."
                }
                coordinator.quiesce()
                val finished = coordinator.snapshot().undelivered.firstOrNull { it.id == id }
                finished?.outcome?.valueOrFail()
                assumeTrue("The upload's record completed before the engine died: inconclusive.", finished == null)
                val resent = Await.firstOrNull(timeout = 60.seconds) { coordinator.snapshot().keptResults[id] }
                checkNotNull(resent) { "The next engine didn't finish sending the saved upload within 60 s." }
                    .valueOrFail()
                next.getProperties(S3Path.fromString(key)).valueOrFail().size shouldBe data.size.toLong()
            } finally {
                // Whatever failed: the saved upload is cancelled on the engine that has it, which then stops, so no
                // resend writes after the prefix's cleanup; then the scope's hold work goes, so the retry rule's next
                // attempt in this process finds none of it (as ReattachInstrumentationTest's does).
                withContext(NonCancellable + Dispatchers.Default) {
                    withTimeoutOrNull(ENGINE_TEARDOWN_TIMEOUT) {
                        val runtime = TransferRuntime.get(context)
                        runtime.registry.all.forEach {
                            it.control.send(id, TransferCommand.CANCEL)
                            it.quiesce()
                        }
                        runtime.shutdownForTests()
                    }
                }
                workManager.cancelUniqueWork(HoldWorkData.uniqueName(scope.hash16))
            }
        }
    }

    private companion object {
        // Within the 30 s S3DeviceTestBase's hard bound leaves past runTest's bound and the prefix's cleanup.
        val ENGINE_TEARDOWN_TIMEOUT = 10.seconds
    }
}
