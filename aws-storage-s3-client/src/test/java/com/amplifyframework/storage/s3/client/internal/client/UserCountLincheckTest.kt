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
package com.amplifyframework.storage.s3.client.internal.client

import java.util.concurrent.atomic.AtomicInteger
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Lincheck model checking of a context's atomic word (§7 rule 4; spike J6): acquires, retains, releases and closes in
 * every interleaving answer as some order of them run one at a time does, and the SDK clients close exactly when the
 * word ends closed with no user, once.
 */
class UserCountLincheckTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val idle = AtomicInteger()
    private val count = UserCount { idle.incrementAndGet() }

    // The users hold took and releaseHeld hasn't given back; one non-parallel group keeps it in step with the word.
    private var held = 0

    /** A call or a bind: true if it took a user, which it gives back before it returns. */
    @Operation
    fun use(): Boolean {
        if (!count.acquire()) return false
        count.release()
        return true
    }

    /** A transfer admitted: true if it took a user, which it keeps until releaseHeld. */
    @Operation(nonParallelGroup = HOLDER)
    fun hold(): Boolean = count.acquire().also { if (it) held++ }

    /** An abort a held transfer launches: true if a user is held, retaining one more, which releaseHeld gives back. */
    @Operation(nonParallelGroup = HOLDER)
    fun retainHeld(): Boolean {
        if (held == 0) return false
        count.retain()
        held++
        return true
    }

    /** A transfer forgotten, or its abort ended: gives back a user held, or returns false if none is held. */
    @Operation(nonParallelGroup = HOLDER)
    fun releaseHeld(): Boolean {
        if (held == 0) return false
        held--
        count.release()
        return true
    }

    @Operation
    fun close(): Boolean = count.close()

    /** After every run: the SDK clients closed once if the word ended closed with no user, and never otherwise. */
    @Validate
    fun closedExactlyWhenIdle() {
        val expected = if (count.isClosed && count.users == 0L) 1 else 0
        check(idle.get() == expected) { "onIdle ran ${idle.get()} times; expected $expected." }
        check(count.users == held.toLong()) { "The word holds ${count.users} users; $held are held." }
    }

    @Test
    fun `a close racing the last release closes the SDK clients once, whichever comes first`() = modelCheck {
        initial { actor(UserCountLincheckTest::hold) }
        parallel {
            thread { actor(UserCountLincheckTest::releaseHeld) }
            thread { actor(UserCountLincheckTest::close) }
        }
    }

    @Test
    fun `a use or a hold racing a close is admitted and keeps the clients open, or is refused`() = modelCheck {
        parallel {
            thread {
                actor(UserCountLincheckTest::hold)
                actor(UserCountLincheckTest::releaseHeld)
            }
            thread { actor(UserCountLincheckTest::close) }
            thread { actor(UserCountLincheckTest::use) }
        }
    }

    @Test
    fun `two closes racing while a user is held close it once`() = modelCheck {
        initial { actor(UserCountLincheckTest::hold) }
        parallel {
            thread {
                actor(UserCountLincheckTest::close)
                actor(UserCountLincheckTest::releaseHeld)
            }
            thread { actor(UserCountLincheckTest::close) }
        }
    }

    @Test
    fun `an abort's retained user racing a close and a use keeps the clients open until both held users go back`() =
        modelCheck {
            initial { actor(UserCountLincheckTest::hold) }
            parallel {
                thread {
                    actor(UserCountLincheckTest::retainHeld)
                    actor(UserCountLincheckTest::releaseHeld)
                    actor(UserCountLincheckTest::releaseHeld)
                }
                thread { actor(UserCountLincheckTest::close) }
                thread { actor(UserCountLincheckTest::use) }
            }
        }

    @Test
    fun `random scenarios of every operation behave as the operations run one at a time`() =
        modelCheck(randomScenarios = 20)

    // Sized as the registry's: a scenario of its own finds a race in about a second (J6).
    private fun modelCheck(randomScenarios: Int = 0, scenario: (DSLScenarioBuilder.() -> Unit)? = null) =
        Lincheck.runConcurrentTest(
            LincheckSettings {
                invocationTimeoutMs = 10_000
                modelChecking()
                scenarioGeneration {
                    this.randomScenarios = randomScenarios
                    invocationsPerScenario = if (scenario == null) 500 else 1_000
                    threads = 3
                    operationsPerThread = 3
                    printExecutionScenarios = false
                    scenario?.let { addCustomScenario(it) }
                }
            },
            UserCountLincheckTest::class
        )

    private companion object {
        const val HOLDER = "holder"
    }
}
