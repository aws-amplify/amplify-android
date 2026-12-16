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
package com.amplifyframework.storage.s3.client.internal.store

import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * ScopeLocks on real threads (plan §7 rule 4); Lincheck can't run it, since its tryLock is file I/O (J6 finding 9).
 * Run five times locally with `--tests '*Stress*' --rerun`.
 */
class ScopeLocksStressTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `of 64 racing owners one takes the lock, and a racing release never makes a taker see another's lock`() =
        runTest(timeout = 50.seconds) {
            withThreads(THREADS) { threads ->
                repeat(ROUNDS) { round ->
                    // Given: a lock file no one holds, and 64 owners
                    val lockFile = File(folder.root, "round-$round.lock")
                    val owners = List(THREADS) { Any() }

                    // When: all ask at once; then the winner releases as the 63 others ask again, up to 4 times each
                    val first = racing(threads, THREADS) { ScopeLocks.tryLockExclusive(lockFile, owners[it]) }
                    val winner = first.indexOf(ScopeLocks.Outcome.Acquired)
                    val second = racing(threads, THREADS) { index ->
                        if (index == winner) {
                            listOf(if (ScopeLocks.release(lockFile, owners[index])) RELEASED else NOT_RELEASED)
                        } else {
                            // Each asks until it has the lock, keeping every answer.
                            val outcomes = mutableListOf<ScopeLocks.Outcome>()
                            repeat(ASKS) {
                                if (ACQUIRED !in
                                    outcomes
                                ) {
                                    outcomes += ScopeLocks.tryLockExclusive(lockFile, owners[index])
                                }
                            }
                            outcomes
                        }
                    }

                    // Then: one owner took the lock first; afterwards at most one other took it, and every other
                    // answer was "held in this JVM", never another owner's lock seen through a second channel
                    withClue("round $round") {
                        first.count { it == ACQUIRED } shouldBe 1
                        first.filter { it != ACQUIRED }.forEach { it shouldBe ScopeLocks.Outcome.HeldInThisJvm }
                        second[winner] shouldBe listOf(RELEASED)
                        val takers = second.indices.filter { it != winner && ACQUIRED in second[it] }
                        (takers.size <= 1).shouldBeTrue()
                        second.filterIndexed { index, _ -> index != winner }.flatten().forEach {
                            it shouldBeIn listOf(ACQUIRED, ScopeLocks.Outcome.HeldInThisJvm)
                        }
                        takers.forEach { ScopeLocks.release(lockFile, owners[it]).shouldBeTrue() }
                        // The file is free: a channel of the test's own takes its lock and lets it go.
                        RandomAccessFile(lockFile, "rw").channel.use { channel ->
                            channel.tryLock().shouldNotBeNull().release()
                        }
                    }
                }
            }
        }

    private companion object {
        const val THREADS = 64
        const val ROUNDS = 200

        // Each ask resolves the canonical path, a system call: more make the test slower, not the race tighter.
        const val ASKS = 4
        const val RELEASED = "released"
        const val NOT_RELEASED = "not released"
        val ACQUIRED = ScopeLocks.Outcome.Acquired
    }
}
