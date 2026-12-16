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
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Real-thread stress for the registry (§7 rule 4): Kotlin has no thread sanitizer, so races run on real threads. */
class CoordinatorRegistryStressTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val spellings =
        listOf(ScopeKey.of("caf\u00E9-uploads", "us-east-1"), ScopeKey.of("cafe\u0301-uploads", "us-east-1"))
    private val contexts: List<ServiceContext> = List(32) { testContext() }

    @Test
    fun `racing first uses and registrations build one coordinator, and bind each context at most once`() =
        runTest(timeout = 50.seconds) {
            withThreads(64) { threads ->
                repeat(200) { round ->
                    // Given: a registry that counts its builds
                    val builds = AtomicInteger()
                    val registry = CoordinatorRegistry(build = { scope ->
                        builds.incrementAndGet()
                        BindingCoordinator(scope)
                    })

                    // When: 32 threads ask for the scope, in either spelling, while 32 register a context each for it
                    val results = racing(threads, 64) { index ->
                        if (index % 2 == 0) {
                            registry.coordinator(spellings[index / 2 % 2])
                        } else {
                            registry.register(contexts[index / 2], setOf(spellings[0]))
                            null
                        }
                    }

                    // Then: one coordinator, built once, for every caller; every context registered, and each bound
                    // at most once, a registration after the build binding at once
                    withClue("round $round") {
                        builds.get() shouldBe 1
                        val coordinator = results.filterNotNull().distinct().single()
                        registry.contexts(spellings[1]) shouldHaveSize 32
                        registry.contexts(spellings[0]) shouldContainAll contexts
                        coordinator.bound.shouldBeUnique()
                        contexts.containsAll(coordinator.bound) shouldBe true
                    }
                }
            }
        }
}
