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
package com.amplifyframework.appsync

import com.amplifyframework.api.graphql.model.ModelMutation
import com.amplifyframework.api.graphql.model.ModelSubscription
import com.amplifyframework.appsync.testutils.TestBackends
import com.amplifyframework.appsync.testutils.awaitSubscriptionData
import com.amplifyframework.appsync.testutils.mutateData
import com.amplifyframework.appsync.testutils.runSuspending
import com.amplifyframework.appsync.testutils.uniqueId
import com.amplifyframework.core.model.LazyModelReference
import com.amplifyframework.core.model.LoadedModelReference
import com.amplifyframework.core.model.Model
import com.amplifyframework.core.model.includes
import com.amplifyframework.datastore.generated.model.HasOneChild
import com.amplifyframework.datastore.generated.model.Parent
import com.amplifyframework.datastore.generated.model.ParentPath
import com.amplifyframework.testutils.DeviceFarmTestBase
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.After
import org.junit.Test

/**
 * Relationships on models delivered over a subscription. The subscription path deserializes models
 * separately from the query path, so a lazy reference resolving on a queried model says nothing about
 * one that arrived over the WebSocket.
 *
 * Ported from the `aws-api` plugin's `GraphQLLazySubscribeInstrumentationTest`, which runs against the
 * same API. Parent ids carry this run's prefix, because other devices subscribe to the same API at the
 * same time.
 */
class LazySubscriptionInstrumentationTest : DeviceFarmTestBase() {

    private var created: AmplifyAppSyncClient? = null

    // Built on first use rather than in a @Before, so a test skipped for want of config never builds one.
    private val client: AmplifyAppSyncClient
        get() = created ?: TestBackends.api(TestBackends.LAZY).apiKeyClient().also { created = it }

    @After
    fun tearDown() {
        created?.close()
    }

    @Test
    fun subscribeWithNoIncludesOnCreate() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()

        val received = client.awaitSubscriptionData(ModelSubscription.onCreate(Parent::class.java), matches = {
            it.id ==
                parent.id
        }) {
            client.mutateData(ModelMutation.create(hasOneChild))
            client.mutateData(ModelMutation.create(parent))
        }

        lazyChild(received) shouldBe hasOneChild.id to hasOneChild.content

        delete(hasOneChild, parent)
    }

    @Test
    fun subscribeWithIncludesOnCreate() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()

        val received = client.awaitSubscriptionData(
            ModelSubscription.onCreate<Parent, ParentPath>(Parent::class.java) { includes(it.child) },
            matches = { it.id == parent.id }
        ) {
            client.mutateData(ModelMutation.create(hasOneChild))
            client.mutateData(ModelMutation.create<Parent, ParentPath>(parent) { includes(it.child) })
        }

        loadedChild(received) shouldBe hasOneChild.id to hasOneChild.content

        delete(hasOneChild, parent)
    }

    @Test
    fun subscribeWithNoIncludesOnUpdate() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val hasOneChild2 = HasOneChild.builder().content("Child2").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(hasOneChild))
        client.mutateData(ModelMutation.create(hasOneChild2))
        client.mutateData(ModelMutation.create(parent)).parentChildId shouldBe hasOneChild.id

        val received = client.awaitSubscriptionData(ModelSubscription.onUpdate(Parent::class.java), matches = {
            it.id ==
                parent.id
        }) {
            client.mutateData(ModelMutation.update(parent.copyOfBuilder().parentChildId(hasOneChild2.id).build()))
        }

        received.parentChildId shouldBe hasOneChild2.id
        lazyChild(received) shouldBe hasOneChild2.id to hasOneChild2.content

        delete(hasOneChild, hasOneChild2, parent)
    }

    @Test
    fun subscribeWithIncludesOnUpdate() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val hasOneChild2 = HasOneChild.builder().content("Child2").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(hasOneChild))
        client.mutateData(ModelMutation.create(hasOneChild2))
        client.mutateData(ModelMutation.create(parent))

        val received = client.awaitSubscriptionData(
            ModelSubscription.onUpdate<Parent, ParentPath>(Parent::class.java) { includes(it.child) },
            matches = { it.id == parent.id }
        ) {
            client.mutateData(
                ModelMutation.update<Parent, ParentPath>(
                    parent.copyOfBuilder().parentChildId(hasOneChild2.id).build()
                ) {
                    includes(it.child)
                }
            )
        }

        received.parentChildId shouldBe hasOneChild2.id
        loadedChild(received) shouldBe hasOneChild2.id to hasOneChild2.content

        delete(hasOneChild, hasOneChild2, parent)
    }

    @Test
    fun subscribeWithNoIncludesOnDelete() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(hasOneChild))
        client.mutateData(ModelMutation.create(parent))

        val received = client.awaitSubscriptionData(ModelSubscription.onDelete(Parent::class.java), matches = {
            it.id ==
                parent.id
        }) {
            client.mutateData(ModelMutation.delete(parent))
        }

        lazyChild(received) shouldBe hasOneChild.id to hasOneChild.content

        delete(hasOneChild)
    }

    @Test
    fun subscribeWithIncludesOnDelete() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        val parent = Parent.builder().id(uniqueId()).parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(hasOneChild))
        client.mutateData(ModelMutation.create(parent))

        val received = client.awaitSubscriptionData(
            ModelSubscription.onDelete<Parent, ParentPath>(Parent::class.java) { includes(it.child) },
            matches = { it.id == parent.id }
        ) {
            client.mutateData(ModelMutation.delete<Parent, ParentPath>(parent) { includes(it.child) })
        }

        loadedChild(received) shouldBe hasOneChild.id to hasOneChild.content

        delete(hasOneChild)
    }

    /** Loads the child through the delivered model's lazy reference: a second, real round trip. */
    private suspend fun lazyChild(parent: Parent): Pair<String, String> {
        val child = parent.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()
        return child.id to child.content
    }

    private fun loadedChild(parent: Parent): Pair<String, String> {
        val child = parent.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()
        return child.id to child.content
    }

    private suspend fun delete(vararg models: Model) {
        models.forEach { client.mutate(ModelMutation.delete(it)) }
    }
}
