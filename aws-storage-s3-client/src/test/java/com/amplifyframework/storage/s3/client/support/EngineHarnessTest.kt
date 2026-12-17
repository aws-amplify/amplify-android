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
package com.amplifyframework.storage.s3.client.support

import io.kotest.assertions.withClue
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The engine tests' own harness: what a failing engine test reports. */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineHarnessTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `a failing engine test reports its own failure while its store holds every call, shielded or not`() {
        listOf(false, true).forEach { shielded ->
            // Given: an engine test whose store holds every call, through its caller's cancellation too when shielded,
            // and whose body fails while the writer waits at that gate, as a broken assertion would
            val failure = AssertionError("expected:<WAITING> but was:<FAILED>")

            // When
            val thrown = runCatching {
                engineTest(timeout = 5.seconds) { engine ->
                    engine.store.shielded = shielded
                    engine.store.holdAll(CompletableDeferred())
                    engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
                    runCurrent()
                    throw failure
                }
            }.exceptionOrNull()

            // Then: the test fails with the body's own failure, never a timeout that hides it
            withClue("shielded = $shielded") { thrown?.asThrown() shouldBeSameInstanceAs failure }
        }
    }
}
