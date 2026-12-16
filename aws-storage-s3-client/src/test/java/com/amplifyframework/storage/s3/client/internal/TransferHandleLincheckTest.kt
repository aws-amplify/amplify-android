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
import com.amplifyframework.storage.s3.client.support.snapshot
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Lincheck model checking of the handle (§7 rule 4; spike J6): each test explores the interleavings of a hand-written
 * scenario, or of random ones, and checks every outcome against the operations run one at a time.
 */
class TransferHandleLincheckTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // Lincheck builds this class anew for each run, so the ID is fixed. The lane runs inline: Lincheck sees only the
    // threads it starts.
    private val control = RecordingControl()
    private val handle = TransferHandle<Int>(
        TransferId("4f9d6c1e-0b7a-4c55-9a3e-2f1b8d7c6e5a"),
        snapshot(IN_PROGRESS),
        control,
        TransferDelivery(Dispatchers.Unconfined)
    ).also(control::watch)

    @Operation
    fun command(@Param(gen = IntGen::class, conf = "0:2") index: Int) = handle.command(TransferCommand.entries[index])

    @Operation
    fun publish(@Param(gen = IntGen::class, conf = "1:3") bytes: Int) =
        handle.publish(snapshot(IN_PROGRESS, bytes.toLong()))

    @Operation
    fun finish() = handle.finish(Result.Success(7), snapshot(COMPLETED, 100))

    @Operation
    suspend fun result() = handle.result()

    @Operation
    fun state() = handle.state

    // Asks for the result from a coroutine cancelled before it starts, once the state is terminal.
    @Operation
    fun cancelledCallerOnceTerminal(): String {
        if (!handle.state.isTerminal) return "not terminal"
        var outcome = "suspended"
        suspend { handle.result() }.startCoroutine(
            Continuation(Job().apply { cancel() }) { outcome = if (it.isSuccess) "result" else "cancelled" }
        )
        return outcome
    }

    @Operation
    fun takenCount() = control.taken.size

    @Operation
    fun commandsAfterTerminal() = control.commands.count { it.afterTerminal }

    @Test
    fun `no command reaches the control once the state is terminal`() = modelCheck {
        parallel {
            thread {
                actor(TransferHandleLincheckTest::command, 0)
                actor(TransferHandleLincheckTest::command, 2)
            }
            thread { actor(TransferHandleLincheckTest::finish) }
        }
        post { actor(TransferHandleLincheckTest::commandsAfterTerminal) }
    }

    @Test
    fun `no result call returns before the control has the taken notice`() = modelCheck {
        // J6's scenario: the call that may not send the notice reads the count once it has the result (D35)
        initial { actor(TransferHandleLincheckTest::finish) }
        parallel {
            thread { actor(TransferHandleLincheckTest::result) }
            thread {
                actor(TransferHandleLincheckTest::result)
                actor(TransferHandleLincheckTest::takenCount)
            }
        }
    }

    @Test
    fun `from the terminal state on, a cancelled caller gets the result at once`() = modelCheck {
        parallel {
            thread { actor(TransferHandleLincheckTest::finish) }
            thread { actor(TransferHandleLincheckTest::cancelledCallerOnceTerminal) }
        }
    }

    @Test
    fun `a snapshot published during the finish never replaces the terminal one`() = modelCheck {
        parallel {
            thread {
                actor(TransferHandleLincheckTest::publish, 1)
                actor(TransferHandleLincheckTest::publish, 2)
            }
            thread { actor(TransferHandleLincheckTest::finish) }
        }
        post { actor(TransferHandleLincheckTest::state) }
    }

    @Test
    fun `random scenarios of every operation behave as the operations run one at a time`() =
        modelCheck(randomScenarios = 10)

    // Sized to run in seconds, as J6 measured: a scenario of its own finds each race in about a second.
    private fun modelCheck(randomScenarios: Int = 0, scenario: (DSLScenarioBuilder.() -> Unit)? = null) =
        Lincheck.runConcurrentTest(
            LincheckSettings {
                invocationTimeoutMs = 10_000
                modelChecking()
                scenarioGeneration {
                    this.randomScenarios = randomScenarios
                    invocationsPerScenario = if (scenario == null) 500 else 1_000
                    threads = 2
                    operationsPerThread = 3
                    printExecutionScenarios = false
                    scenario?.let { addCustomScenario(it) }
                }
            },
            TransferHandleLincheckTest::class
        )
}
