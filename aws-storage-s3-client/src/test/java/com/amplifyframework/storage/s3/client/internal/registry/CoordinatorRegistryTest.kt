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

import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.support.testConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.lang.ref.WeakReference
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

    // The references the registry made, which a test clears as the GC would.
    private val references = mutableListOf<WeakReference<ServiceContext>>()
    private val registry = CoordinatorRegistry { context -> WeakReference(context).also { references += it } }

    @Test
    fun `contexts registered for one scope are all listed, oldest first`() {
        // Given
        val first = context()
        val second = context()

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
        val released = context()
        val kept = context()
        registry.register(released, setOf(default))
        registry.register(kept, setOf(photos))
        references.first().clear()

        // When: before and after another context registers, for photos only
        val listedBefore = registry.contexts(default)
        val countBefore = registry.entryCount
        val scopesBefore = registry.scopeCount
        registry.register(context(), setOf(photos))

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
        val contexts = List(8) { context() }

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

    private fun context() = ServiceContext(
        settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
        identityIdProvider = null,
        clients = SdkClientCache(mockk(), "us-east-1")
    )
}
