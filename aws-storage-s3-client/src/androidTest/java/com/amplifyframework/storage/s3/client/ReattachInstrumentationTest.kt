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
 * Reattach on a device (§5.17): an upload whose transfer engine dies mid-PutObject, as a process death ends it, is
 * rebuilt from its SQLite record by the next engine's load, which the next client's construction (its warm start) or
 * its first upload starts, whichever reaches the coordinator first, and sent again whole, with that client's
 * credentials, with no call of the app's for it. The engine's death is `TransferRuntime.killForTests()`, as a real
 * kill and relaunch stays a manual procedure (§7 rule 7). Every object the test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class ReattachInstrumentationTest : S3DeviceTestBase() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "s3-client-reattach-${UUID.randomUUID()}")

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
     * An upload cut by its engine's death mid-PutObject, its first record saved, is sent again whole by the next
     * client's engine, whose own result for it is a success, and S3 then holds the whole file under its key. A run
     * whose upload completed before the death, as its handle or its record shows, is inconclusive; one whose upload
     * failed, or whose record the next engine could only fail, fails, as Swift's counterpart does.
     */
    @Test
    fun anUploadCutByItsEnginesDeathIsSentAgainByTheNextClient() = deviceTest {
        // Given: a 4 MiB file and a key under a new prefix, and a first client whose upload of it has started
        val first = IntegClients.client()
        val configuration = IntegClients.configuration
        val bucket = configuration.bucket
        val scope = ScopeKey.of(bucket, configuration.region)
        val prefix = TestPrefix.create()
        val key = prefix.key("restarted.bin")
        val data = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val local = File(directory, "restarted.bin").apply { writeBytes(data) }
        val trigger = File(directory, "trigger.txt").apply { writeText("The next client's first upload.") }

        prefix.cleaningUp(first.s3Client, bucket) {
            val operation = first.uploadFile(S3Path.fromString(key), local)
            val id = TransferId(operation.transferId)
            try {
                operation.progress.first { it.state == S3TransferState.IN_PROGRESS || it.state.isTerminal }
                // Its first record is acknowledged, so the next engine finds it: the attempt doesn't wait for it.
                TransferRuntime.get(context).registry.coordinator(scope).quiesce()

                // When: the engine dies, as a process death ends it, and a new client uploads another file
                TransferRuntime.get(context).killForTests()
                // An upload that failed fails the test with its cause; one that completed can't show a resend.
                if (operation.state.isTerminal) operation.result().valueOrFail()
                assumeTrue("The upload completed before the engine died: inconclusive.", !operation.state.isTerminal)
                val next = IntegClients.client()
                next.uploadFile(S3Path.fromString(prefix.key("trigger.txt")), trigger).result().valueOrFail()

                // Then: the next engine's load, which ran before the trigger's result, rebuilt the saved upload and
                // sent it again, with a result of its own, and S3 holds the whole file under its key. A record that
                // finished failed, as one the next engine couldn't rebuild is, fails the test with its error.
                val coordinator = TransferRuntime.get(context).registry.coordinator(scope)
                val finished = coordinator.snapshot().undelivered.firstOrNull { it.id == id }
                finished?.outcome?.valueOrFail()
                assumeTrue("The upload's record completed before the engine died: inconclusive.", finished == null)
                val resent = Await.firstOrNull(timeout = 60.seconds) { coordinator.snapshot().keptResults[id] }
                checkNotNull(resent) { "The next engine didn't finish sending the saved upload within 60 s." }
                    .valueOrFail()
                next.getProperties(S3Path.fromString(key)).valueOrFail().size shouldBe data.size.toLong()
            } finally {
                // Whatever failed: the saved upload is cancelled on the engine that has it, as Swift's teardown cancels
                // the transfer it was handed, and that engine stops, so no resend writes after the prefix's cleanup;
                // then the scope's hold work goes, so the retry rule's next attempt in this process finds none of it.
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
                WorkManager.getInstance(context).cancelUniqueWork(HoldWorkData.uniqueName(scope.hash16))
            }
        }
    }

    private companion object {
        // Within the 30 s S3DeviceTestBase's hard bound leaves past runTest's bound and the prefix's cleanup.
        val ENGINE_TEARDOWN_TIMEOUT = 10.seconds
    }
}
