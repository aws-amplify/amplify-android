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
package com.amplifyframework.storage.s3.client.internal.registry

import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import io.mockk.mockk
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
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
 * Lincheck model checking of the registry (§7 rule 4; spike J6): its operations' interleavings must each give what
 * some order of them run one at a time gives.
 */
class CoordinatorRegistryLincheckTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // Lincheck builds this class anew for each run; scopes and contexts are made before, so no operation normalizes.
    private val scopes = listOf(ScopeKey.of("my-photos", "us-east-1"), ScopeKey.of("my-videos", "us-east-1"))
    private val contexts: List<ServiceContext> = List(2) { shared[it] }
    private val builds = AtomicInteger()
    private val registry = CoordinatorRegistry(
        build = { scope -> NumberedCoordinator(scope, builds.incrementAndGet()) },
        // Strong references, so the model checker never sees a collection.
        newReference = { context -> StrongReference(context) }
    )

    /** The number of the coordinator a scope got, in build order: the same at every call for one scope. */
    @Operation
    fun coordinator(@Param(gen = IntGen::class, conf = "0:1") scope: Int) = registry.coordinator(scopes[scope]).number

    @Operation
    fun register(@Param(gen = IntGen::class, conf = "0:1") context: Int) =
        registry.register(contexts[context], setOf(scopes[0]))

    /** How many registrations the first scope holds. */
    @Operation
    fun registered() = registry.contexts(scopes[0]).size

    /** How many contexts the first scope's coordinator was bound to, or -1 before it is built. */
    @Operation
    fun bound() = registry.all.firstOrNull { it.scope == scopes[0] }?.bound?.get() ?: -1

    @Test
    fun `one scope's first uses build one coordinator, whoever asks first`() = modelCheck {
        parallel {
            thread { actor(CoordinatorRegistryLincheckTest::coordinator, 0) }
            thread { actor(CoordinatorRegistryLincheckTest::coordinator, 0) }
        }
        post { actor(CoordinatorRegistryLincheckTest::coordinator, 1) }
    }

    @Test
    fun `a registration racing the first use is bound exactly when it comes after the build`() = modelCheck {
        parallel {
            thread { actor(CoordinatorRegistryLincheckTest::coordinator, 0) }
            thread {
                actor(CoordinatorRegistryLincheckTest::register, 0)
                actor(CoordinatorRegistryLincheckTest::register, 1)
            }
        }
        post {
            actor(CoordinatorRegistryLincheckTest::registered)
            actor(CoordinatorRegistryLincheckTest::bound)
        }
    }

    @Test
    fun `random scenarios of every operation behave as the operations run one at a time`() =
        modelCheck(randomScenarios = 10)

    // Sized as the handle's: a scenario of its own finds a race in about a second (J6).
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
            CoordinatorRegistryLincheckTest::class
        )

    /** A coordinator that counts its binds, numbered in build order. */
    internal class NumberedCoordinator(val scope: ScopeKey, val number: Int) : ScopeCoordinator {
        val bound = AtomicInteger()

        override fun bind(context: ServiceContext) {
            bound.incrementAndGet()
        }
    }

    // A reference that never clears.
    private class StrongReference(private val held: ServiceContext) : WeakReference<ServiceContext>(held) {
        override fun get(): ServiceContext = held
    }

    private companion object {
        // Made once: a context is a mock, and mocks are slow to make for each of Lincheck's runs.
        val shared: List<ServiceContext> = List(2) { mockk(relaxed = true) }
    }
}
