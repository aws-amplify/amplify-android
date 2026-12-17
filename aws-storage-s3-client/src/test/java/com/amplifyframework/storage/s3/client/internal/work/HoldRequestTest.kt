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
package com.amplifyframework.storage.s3.client.internal.work

import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.ENQUEUED
import com.amplifyframework.storage.s3.client.support.TestWorkManager
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.settle
import com.amplifyframework.storage.s3.client.support.waitingTransfer
import com.amplifyframework.storage.s3.client.support.workManagerTest
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The hold work's request (§5.9) as WorkManager saves it, on API 30 and 31: expedited work needs `ForegroundInfo` below
 * 31, so only 31+ expedites a first run, and a REPLACE after a stop never does, so re-runs don't spend the quota.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 31])
class HoldRequestTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var work: TestWorkManager

    @Before
    fun setUp() {
        work = TestWorkManager()
    }

    @After
    fun tearDown() = work.close()

    @Test
    fun `the hold work is the worker with both tags and its data, on a connected network, backing off from 30 s`() =
        workManagerTest(work) { engine ->
            // When: a persisted transfer makes the coordinator enqueue the scope's hold work
            engine.waitingTransfer()
            settle()

            // Then: WorkManager saved the worker's class, the unique name's one work with both tags and the scope's
            // data, a connected network, an exponential 30 s backoff and no delay, expedited, falling back to a
            // regular job, only on API 31+
            val info = work.infos().single()
            info.state shouldBe ENQUEUED
            info.tags shouldBe setOf(
                "com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker",
                "amplify-s3",
                "amplify-s3-7854079d79d63ca3"
            )
            val spec = checkNotNull(work.spec(info.id))
            spec.workerClassName shouldBe "com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker"
            spec.input shouldBe HoldWorkData.encode(photos)
            spec.constraints.requiredNetworkType shouldBe NetworkType.CONNECTED
            spec.backoffPolicy shouldBe BackoffPolicy.EXPONENTIAL
            spec.backoffDelayDuration shouldBe 30_000L
            spec.initialDelay shouldBe 0L
            spec.expedited shouldBe (Build.VERSION.SDK_INT >= 31)
            if (Build.VERSION.SDK_INT >= 31) {
                spec.outOfQuotaPolicy shouldBe OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST
            }
        }

    @Test
    fun `a REPLACE after a stop is never expedited`() = workManagerTest(work) { engine ->
        // Given: a run attached for a persisted transfer
        engine.waitingTransfer()
        settle()
        val first = work.infos().single()
        work.driver.setAllConstraintsMet(first.id)
        settle()

        // When: WorkManager stops it at once, so its next run backs off 30 s
        work.driver.stopRunningWorkWithReason(first.id, WorkInfo.STOP_REASON_TIMEOUT)
        settle()

        // Then: the query after the stop replaced it with a request that isn't expedited, on API 31 too
        val replaced = work.infos().single()
        replaced.id shouldNotBe first.id
        checkNotNull(work.spec(replaced.id)).expedited shouldBe false
    }
}
