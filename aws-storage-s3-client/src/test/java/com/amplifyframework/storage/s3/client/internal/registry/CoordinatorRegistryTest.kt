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
import com.amplifyframework.storage.s3.client.support.testContext
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class CoordinatorRegistryTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val photos = ScopeKey.of("my-photos", "eu-west-1")
    private val default = ScopeKey.of("my-app-bucket", "us-east-1")

    // The references the registry made, which a test clears as the GC would, and the coordinators it built.
    private val references = mutableListOf<WeakReference<ServiceContext>>()
    private val built = CopyOnWriteArrayList<BindingCoordinator>()
    private val registry = CoordinatorRegistry(
        build = { scope -> BindingCoordinator(scope).also { built += it } },
        newReference = { context -> WeakReference(context).also { references += it } }
    )

    @Test
    fun `contexts registered for one scope are all listed, oldest first`() {
        // Given
        val first = testContext()
        val second = testContext()

        // When
        registry.register(first, setOf(default))
        registry.register(second, setOf(default, photos))

        // Then
        registry.contexts(default) shouldBe listOf(first, second)
        registry.contexts(photos) shouldBe listOf(second)
        registry.entryCount shouldBe 3
    }

    @Test
    fun `a cleared context is no longer listed, and the next registration forgets it in every scope`() {
        // Given: a context registered for the default scope, which the GC then clears, and one for photos
        val released = testContext()
        val kept = testContext()
        registry.register(released, setOf(default))
        registry.register(kept, setOf(photos))
        references.first().clear()

        // When: before and after another context registers, for photos only
        val listedBefore = registry.contexts(default)
        val countBefore = registry.entryCount
        val scopesBefore = registry.scopeCount
        registry.register(testContext(), setOf(photos))

        // Then: reads skip the cleared entry at once, and registering sweeps it out of the default scope too, which,
        // left empty, is dropped
        listedBefore.shouldBeEmpty()
        countBefore shouldBe 2
        scopesBefore shouldBe 2
        registry.entryCount shouldBe 2
        registry.scopeCount shouldBe 1
        registry.contexts(photos).first() shouldBe kept
    }

    @Test
    fun `concurrent registrations are all kept`() {
        // Given: eight contexts
        val contexts = List(8) { testContext() }

        // When: they are registered 2,000 times at once, on the default dispatcher's threads
        runBlocking {
            withTimeout(30.seconds) {
                List(2_000) { index ->
                    async(Dispatchers.Default) { registry.register(contexts[index % contexts.size], setOf(default)) }
                }.awaitAll()
            }
        }

        // Then
        registry.entryCount shouldBe 2_000
        registry.contexts(default).size shouldBe 2_000
    }

    @Test
    fun `a scope's coordinator is built at its first use only, and NFC and NFD spellings share it`() {
        // Given: a bucket name with an accent, spelled composed and decomposed
        val composed = ScopeKey.of("caf\u00E9-uploads", "us-east-1")
        val decomposed = ScopeKey.of("cafe\u0301-uploads", "us-east-1")

        // When
        val first = registry.coordinator(composed)
        val second = registry.coordinator(decomposed)
        val other = registry.coordinator(photos)

        // Then: two coordinators, built once each, oldest first
        second shouldBeSameInstanceAs first
        built.toList() shouldBe listOf(first, other)
        registry.all shouldBe listOf(first, other)
    }

    @Test
    fun `registering for a scope whose coordinator exists binds the context, and builds no other`() {
        // Given: a coordinator for the default scope only
        val coordinator = registry.coordinator(default)
        val context = testContext()

        // When: a context registers for the default scope and photos
        registry.register(context, setOf(default, photos))

        // Then: the default scope's coordinator bound it; photos still has none
        coordinator.bound.toList() shouldBe listOf(context)
        built.toList() shouldBe listOf(coordinator)
    }

    @Test
    fun `a closed registry builds no coordinator, and returns those it built`() {
        // Given
        val coordinator = registry.coordinator(default)

        // When
        val closed = registry.close()

        // Then: it still has the one it built, and builds no other
        closed shouldBe listOf(coordinator)
        registry.coordinator(default) shouldBeSameInstanceAs coordinator
        shouldThrow<IllegalStateException> { registry.coordinator(photos) }.message shouldBe
            "The transfer runtime has stopped."
    }
}

/** A coordinator that records the contexts it is bound to. */
internal class BindingCoordinator(val scope: ScopeKey) : ScopeCoordinator {
    val bound = CopyOnWriteArrayList<ServiceContext>()

    override fun bind(context: ServiceContext) {
        bound += context
    }
}
