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
package com.amplifyframework.storage.s3.client.internal

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.support.RecordingControl
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.snapshot
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Real-thread stress for the handle (§7 rule 4): Kotlin has no thread sanitizer, so races run on real threads. */
class TransferHandleStressTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `racing finishes, commands and results agree in every one of 200 rounds on 64 threads`() =
        runTest(timeout = 50.seconds) {
            val delivery = TransferDelivery(Dispatchers.Default)
            withThreads(64) { threads ->
                repeat(200) { round ->
                    // Given: a transfer in progress
                    val control = RecordingControl()
                    val handle = TransferHandle<Int>(TransferId.random(), snapshot(IN_PROGRESS), control, delivery)
                    control.watch(handle)
                    val countAtWin = AtomicInteger(-1)

                    // When: 16 threads finish it, each with its own value, 32 send each command, and 16 wait for its
                    // result, all at once
                    val outcomes = racing(threads, 64) { index ->
                        when (index % 4) {
                            0 -> handle.finish(Result.Success(index), snapshot(COMPLETED, index.toLong())).also { won ->
                                if (won) countAtWin.set(control.commandCount)
                            }
                            3 -> handle.result()
                            else -> TransferCommand.entries.forEach(handle::command)
                        }
                    }

                    // Then: one finish won; every waiter got its value, taken once; no command arrived once the state
                    // was terminal, nor after the winner's count
                    withClue("round $round") {
                        val winners = outcomes.indices.filter { it % 4 == 0 && outcomes[it] == true }
                        winners.size shouldBe 1
                        val winner = winners.single()
                        outcomes.filterIndexed { index, _ -> index % 4 == 3 }.shouldContainOnly(Result.Success(winner))
                        control.taken shouldBe listOf(handle.id)
                        control.commandCount shouldBe countAtWin.get()
                        control.commands.none { it.afterTerminal }.shouldBeTrue()
                        control.commands.all { it.id == handle.id }.shouldBeTrue()
                        handle.snapshot shouldBe snapshot(COMPLETED, winner.toLong())
                    }
                }
            }
        }
}
