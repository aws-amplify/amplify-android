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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The hold work on a device (§5.9): WorkManager builds [TransferHoldWorker] by its class name, as it does for work an
 * earlier process saved, the scope's unique work carries both tags, and a garbage collection while the run waits
 * leaves its work running. The test's build isn't minified; the shared consumer rules keep the class in apps that are,
 * which a unit test pins.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class TransferHoldInstrumentationTest : S3DeviceTestBase() {
    /**
     * A persisted transfer that waits, runnable, sending nothing, so its scope wants the hold, until it is cancelled;
     * its one record is under the test's own prefix, and no object is written.
     */
    private class WaitingUpload(val id: TransferId, private val key: String) : TransferMachine {
        private var finished = false

        override val progress: S3TransferProgress
            get() = S3TransferProgress(0, null, if (finished) S3TransferState.CANCELLED else S3TransferState.WAITING)

        override val deadline: Long?
            get() = null

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> = when {
            finished -> emptyList()
            event == TransferEvent.Start -> listOf(persist(TransferStatus.IN_PROGRESS, WriteReason.KEY_RESOLVED))
            event == TransferEvent.Command(TransferCommand.CANCEL) -> {
                finished = true
                listOf(
                    persist(TransferStatus.CANCELLED, WriteReason.TERMINAL),
                    TransferAction.Finish(Result.Failure(CANCELLED))
                )
            }
            else -> emptyList()
        }

        override fun deepCopy(): TransferMachine = WaitingUpload(id, key).also { it.finished = finished }

        private fun persist(status: TransferStatus, reason: WriteReason) = TransferAction.Persist(
            TransferRecord(
                id = id,
                revision = 0,
                sequence = 0,
                kind = TransferKind.UPLOAD_FILE,
                status = status,
                key = key,
                createdAtMs = 0,
                updatedAtMs = 0
            ),
            reason
        )

        companion object {
            val CANCELLED = AmplifyS3CancelledException("The test's upload was cancelled.", "Nothing to do.")
        }
    }

    /** A transfer's hold work runs while it is active, built by its class name, and succeeds once it ends. */
    @Test
    fun aHoldRunsWhileATransferIsActive() = deviceTest {
        // Given: a client for the backend's default bucket, and a transfer of its scope that waits, runnable
        val context = ApplicationProvider.getApplicationContext<Context>()
        val client = IntegClients.client()
        val configuration = IntegClients.configuration
        val scope = ScopeKey.of(configuration.bucket, configuration.region)
        val coordinator = TransferRuntime.get(context).registry.coordinator(scope)
        val id = TransferId.random()
        val handle = TransferHandle<S3UploadResult>(
            id,
            S3TransferProgress(0, null, S3TransferState.WAITING),
            coordinator.control,
            TransferDelivery.shared
        )
        val operation = S3Operation(handle)
        val machine = WaitingUpload(id, TestPrefix.create().key("hold.txt"))
        val name = HoldWorkData.uniqueName(scope.hash16)
        val workManager = WorkManager.getInstance(context)

        // When: it is submitted, as a transfer API would
        coordinator.submit(
            TransferRequest(
                id,
                TransferKind.UPLOAD_FILE,
                machine,
                HandleRef.upload(handle),
                operation,
                client.core.context
            )
        )
        try {
            // Then: WorkManager runs the scope's hold work, building the worker by its class name, with both tags
            val running = Await.firstOrNull(HOLD_TIMEOUT) {
                workManager.getWorkInfosForUniqueWorkFlow(name).first()
                    .singleOrNull { it.state == WorkInfo.State.RUNNING }
            } ?: throw AssertionError("The hold work never ran.")
            running.tags shouldContainAll setOf(
                TransferHoldWorker::class.java.name,
                HoldWorkData.TAG,
                HoldWorkData.scopeTag(scope.hash16)
            )

            // When: the runtime collects garbage while the run is attached
            Runtime.getRuntime().gc()
            System.runFinalization()
            delay(GC_SETTLE)

            // Then: the run's future is reachable from the transfer runtime, so its work still runs, where an
            // unreferenced one's would have FAILED within 100 ms (spike S14)
            workManager.getWorkInfoByIdFlow(running.id).first()?.state shouldBe WorkInfo.State.RUNNING

            // When: the transfer is cancelled
            operation.cancel()
            operation.result().errorOrFail<AmplifyS3CancelledException>()

            // Then: the run is let go idle once nothing has been runnable for 5 s, and its work succeeds within 45 s
            Await.until("the hold work to succeed", HOLD_TIMEOUT) {
                workManager.getWorkInfoByIdFlow(running.id).first()?.state == WorkInfo.State.SUCCEEDED
            }
            workManager.getWorkInfoByIdFlow(running.id).first()?.state shouldBe WorkInfo.State.SUCCEEDED
        } finally {
            // Whatever failed: the transfer ends, its taken result deletes its record, and the hold work goes, within
            // a real-time bound, so a later test in this process finds none of them; each is a no-op once done.
            withContext(NonCancellable + Dispatchers.Default) {
                withTimeoutOrNull(TestPrefix.CLEANUP_TIMEOUT) {
                    operation.cancel()
                    operation.result()
                    workManager.cancelUniqueWork(name)
                }
            }
        }
    }

    private companion object {
        // JobScheduler starts work within seconds while the app is visible; the bound leaves room for a slow device.
        val HOLD_TIMEOUT = 45.seconds

        // A collected future FAILs its work 42-78 ms after the collection on API 24 and 35 (spike S14).
        val GC_SETTLE = 1.seconds
    }
}
