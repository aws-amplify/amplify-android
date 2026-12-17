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
package com.amplifyframework.storage.s3.client.internal.transport

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Lincheck model checking of the counter (§7 rule 4): one input is pending, the pump applies it while the transport
 * adds a byte, or starts a pass and adds one, and once every pending input is applied the pump has read the count as
 * it ended, in every interleaving, as in some order of the two run one at a time (G4: none lost).
 */
class ProgressCounterLincheckTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val inputs = AtomicInteger()
    private val counter = ProgressCounter(AttemptTag(TransferId("transfer"), 0, 1), limit = null) {
        inputs.incrementAndGet()
    }
    private val drained = AtomicLong()

    init {
        counter.add(1)
    }

    /** The pump applying one pending Progress input, if there is one. */
    @Operation
    fun pump() {
        if (inputs.get() > 0) {
            inputs.decrementAndGet()
            drained.set(counter.drain())
        }
    }

    @Operation
    fun add() = counter.add(1)

    /** A resend's new pass, which the transport's interceptor starts. */
    @Operation
    fun startPass() = counter.startPass()

    /** What the pump last read once it has applied every pending input. */
    @Operation
    fun settled(): Long {
        while (inputs.get() > 0) {
            inputs.decrementAndGet()
            drained.set(counter.drain())
        }
        return drained.get()
    }

    @Test
    fun `a byte added while the pump drains is never left unposted`() = Lincheck.runConcurrentTest(
        LincheckSettings {
            invocationTimeoutMs = 10_000
            modelChecking()
            scenarioGeneration {
                randomScenarios = 0
                invocationsPerScenario = 1_000
                threads = 2
                operationsPerThread = 1
                printExecutionScenarios = false
                addCustomScenario {
                    parallel {
                        thread { actor(ProgressCounterLincheckTest::pump) }
                        thread { actor(ProgressCounterLincheckTest::add) }
                    }
                    post { actor(ProgressCounterLincheckTest::settled) }
                }
                addCustomScenario {
                    parallel {
                        thread { actor(ProgressCounterLincheckTest::pump) }
                        thread {
                            actor(ProgressCounterLincheckTest::startPass)
                            actor(ProgressCounterLincheckTest::add)
                        }
                    }
                    post { actor(ProgressCounterLincheckTest::settled) }
                }
            }
        },
        ProgressCounterLincheckTest::class
    )
}
