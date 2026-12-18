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
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * listTransfers against the test backend's bucket, signed as the guest: a paused upload saved by one client is
 * listed by the next, after the engine is killed between them as a process death would kill it (§7 rule 7), and its
 * resume completes it. The next engine's list waits for its store's load, which rebuilds the upload (§5.17). Every
 * object is under the test's own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class ListTransfersInstrumentationTest : S3DeviceTestBase() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val directory = File(context.cacheDir, "s3-client-list-transfers-${UUID.randomUUID()}")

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
     * A closed client's upload, paused before it sent anything and saved so, is listed by a client made after the
     * engine is killed: paused, with its own ID, key and file, under a new operation. Its resume uploads the whole
     * file. At its end, whatever failed, the upload is cancelled on the engine that has it, which then stops, as
     * Swift's teardown cancels the transfer it was handed, so nothing writes under the prefix after its cleanup.
     */
    @Test
    fun aClosedClientsPausedUploadIsListedByANewClientAndCompletes() = deviceTest {
        // Given: a file, a key under a new prefix, and a client whose upload of it is paused at once
        val configuration = IntegClients.configuration
        val scope = ScopeKey.of(configuration.bucket, configuration.region)
        val first = IntegClients.client()
        val prefix = TestPrefix.create()
        val key = prefix.key("paused.bin")
        val data = ByteArray(SIZE) { (it % 251).toByte() }
        val local = File(directory, "paused.bin").apply { writeBytes(data) }

        prefix.cleaningUp(first.s3Client, configuration.bucket) {
            val paused = first.uploadFile(S3Path.fromString(key), local)
            val id = TransferId(paused.transferId)
            paused.pause()
            try {
                Await.until("the upload to pause or end") {
                    paused.state != S3TransferState.WAITING && paused.state != S3TransferState.IN_PROGRESS
                }
                if (paused.state != S3TransferState.PAUSED) {
                    // A PutObject that answered before the pause completes it instead: inconclusive; any other end
                    // fails.
                    assumeTrue("The upload completed before its pause.", paused.state != S3TransferState.COMPLETED)
                    paused.result().valueOrFail()
                }
                // PAUSED shows before its key resolves, so it is listed only once its first record is queued;
                // quiesce() then waits for that write, which the kill would drop.
                Await.until("the paused upload's record") {
                    first.listTransfers().valueOrFail().any { it.transferId == paused.transferId }
                }
                TransferRuntime.get(context).registry.coordinator(scope).quiesce()
                first.close()

                // When: the engine is killed, as a process death would kill it, and a new client lists the bucket's
                // transfers, whose store its engine reads and rebuilds the upload from
                TransferRuntime.get(context).killForTests()
                val second = IntegClients.client()
                val listed = second.listTransfers().valueOrFail()

                // Then: the upload is listed, paused, with its ID, its key and its file, under a new operation, not the
                // first engine's; resumed, it uploads the whole file, which S3 then holds
                val transfer = listed.single { it.transferId == paused.transferId }
                transfer.path shouldBe key
                transfer.localFile shouldBe local
                val operation = transfer.kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation
                operation shouldNotBeSameInstanceAs paused
                operation.state shouldBe S3TransferState.PAUSED
                operation.resume()
                operation.result().valueOrFail().item.size shouldBe SIZE.toLong()
                second.getProperties(S3Path.fromString(key)).valueOrFail().size shouldBe SIZE.toLong()
            } finally {
                // Whatever failed: the upload is cancelled on the engine that has it, the first or the next, and that
                // engine stops, so no resend writes after the prefix's cleanup; then the scope's hold work goes, so the
                // retry rule's next attempt in this process finds none of it (as ReattachInstrumentationTest's does).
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
        // Below the default 5 MiB threshold, so one PutObject sends it.
        const val SIZE = 256 * 1024

        // Within the 30 s S3DeviceTestBase's hard bound leaves past runTest's bound and the prefix's cleanup.
        val ENGINE_TEARDOWN_TIMEOUT = 10.seconds
    }
}
