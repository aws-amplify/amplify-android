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
import com.amplifyframework.appsync.testutils.TestBackends
import com.amplifyframework.appsync.testutils.fetchAllPages
import com.amplifyframework.appsync.testutils.mutateData
import com.amplifyframework.appsync.testutils.runSuspending
import com.amplifyframework.core.model.LazyModelList
import com.amplifyframework.core.model.LazyModelReference
import com.amplifyframework.core.model.LoadedModelList
import com.amplifyframework.core.model.LoadedModelReference
import com.amplifyframework.core.model.Model
import com.amplifyframework.core.model.includes
import com.amplifyframework.datastore.generated.model.HasManyChild
import com.amplifyframework.datastore.generated.model.HasManyChildPath
import com.amplifyframework.datastore.generated.model.HasOneChild
import com.amplifyframework.datastore.generated.model.Parent
import com.amplifyframework.datastore.generated.model.ParentPath
import com.amplifyframework.testutils.DeviceFarmTestBase
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.After
import org.junit.Test

/**
 * Lazy and eager (`includes`) loading of relationships returned by create, update and delete
 * mutations.
 *
 * Ported from the `aws-api` plugin's `GraphQLLazy{Create,Update,Delete}InstrumentationTest`, which run
 * against the same API. Each test creates its own models and deletes them afterwards.
 */
class LazyMutationInstrumentationTest : DeviceFarmTestBase() {

    private var created: AmplifyAppSyncClient? = null

    // Built on first use rather than in a @Before, so a test skipped for want of config never builds one.
    private val client: AmplifyAppSyncClient
        get() = created ?: TestBackends.api(TestBackends.LAZY).apiKeyClient().also { created = it }

    @After
    fun tearDown() {
        created?.close()
    }

    // ── Create ──────────────────────────────────────────────────────────

    @Test
    fun createWithNoIncludes() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        client.mutateData(ModelMutation.create(hasOneChild))
        val parent = Parent.builder().parentChildId(hasOneChild.id).build()
        val hasManyChild = HasManyChild.builder().content("Child2").parent(parent).build()

        val created = client.mutateData(ModelMutation.create(parent))
        client.mutateData(ModelMutation.create(hasManyChild))

        created.parentChildId shouldBe hasOneChild.id
        val child = created.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()
        child.id shouldBe hasOneChild.id
        child.content shouldBe hasOneChild.content
        // Loaded after the child was created, so the list reflects it even though the parent's mutation
        // response predates it.
        created.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages() shouldHaveSize 1

        delete(hasOneChild, hasManyChild, parent)
    }

    @Test
    fun createWithIncludes() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        client.mutateData(ModelMutation.create(hasOneChild))
        val parent = Parent.builder().parentChildId(hasOneChild.id).build()

        val created = client.mutateData(
            ModelMutation.create<Parent, ParentPath>(parent) { includes(it.child, it.children) }
        )

        created.id shouldBe parent.id
        created.parentChildId shouldBe hasOneChild.id
        val child = created.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()
        child.id shouldBe hasOneChild.id
        child.content shouldBe hasOneChild.content
        created.children.shouldBeInstanceOf<LoadedModelList<HasManyChild>>().items.shouldBeEmpty()

        delete(hasOneChild, parent)
    }

    @Test
    fun createWithNullOptionalRelationship() = runSuspending {
        val hasManyChild = HasManyChild.builder().content("Child1").parent(null).build()

        val created = client.mutateData(ModelMutation.create(hasManyChild))

        created.id shouldBe hasManyChild.id
        created.content shouldBe "Child1"
        created.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()

        delete(hasManyChild)
    }

    @Test
    fun createWithMissingOptionalRelationship() = runSuspending {
        val hasManyChild = HasManyChild.builder().content("Child1").build()

        val created = client.mutateData(ModelMutation.create(hasManyChild))

        created.id shouldBe hasManyChild.id
        created.content shouldBe "Child1"
        created.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()

        delete(hasManyChild)
    }

    // ── Update ──────────────────────────────────────────────────────────

    @Test
    fun updateWithNoIncludes() = runSuspending {
        val (hasOneChild, hasOneChild2, parent, hasManyChild) = parentWithTwoCandidateChildren()

        val updated = client.mutateData(
            ModelMutation.update(parent.copyOfBuilder().parentChildId(hasOneChild2.id).build())
        )

        updated.id shouldBe parent.id
        updated.parentChildId shouldBe hasOneChild2.id
        val child = updated.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()
        child.id shouldBe hasOneChild2.id
        child.content shouldBe hasOneChild2.content
        updated.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages() shouldHaveSize 1

        delete(hasOneChild, hasOneChild2, hasManyChild, parent)
    }

    @Test
    fun updateWithIncludes() = runSuspending {
        val (hasOneChild, hasOneChild2, parent, hasManyChild) = parentWithTwoCandidateChildren()

        val updated = client.mutateData(
            ModelMutation.update<Parent, ParentPath>(parent.copyOfBuilder().parentChildId(hasOneChild2.id).build()) {
                includes(it.child, it.children)
            }
        )

        updated.id shouldBe parent.id
        updated.parentChildId shouldBe hasOneChild2.id
        val child = updated.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()
        child.id shouldBe hasOneChild2.id
        child.content shouldBe hasOneChild2.content
        updated.children.shouldBeInstanceOf<LoadedModelList<HasManyChild>>().items shouldHaveSize 1

        delete(hasOneChild, hasOneChild2, hasManyChild, parent)
    }

    @Test
    fun updateWithNoIncludesKeepsTheRelationship() = runSuspending {
        val (parent, hasManyChild) = parentWithOneChild()

        val updated = client.mutateData(
            ModelMutation.update(hasManyChild.copyOfBuilder().content("Child2-Updated").build())
        )

        updated.id shouldBe hasManyChild.id
        updated.content shouldBe "Child2-Updated"
        updated.parent.shouldBeInstanceOf<LazyModelReference<Parent>>().fetchModel().shouldNotBeNull().id shouldBe
            parent.id

        delete(hasManyChild, parent)
    }

    @Test
    fun updateWithIncludesKeepsTheRelationship() = runSuspending {
        val (parent, hasManyChild) = parentWithOneChild()

        val updated = client.mutateData(
            ModelMutation.update<HasManyChild, HasManyChildPath>(
                hasManyChild.copyOfBuilder().content("Child2-Updated").build()
            ) {
                includes(it.parent)
            }
        )

        updated.id shouldBe hasManyChild.id
        updated.content shouldBe "Child2-Updated"
        updated.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldNotBeNull().id shouldBe parent.id

        delete(hasManyChild, parent)
    }

    @Test
    fun updateWithNoIncludesCanRemoveTheRelationship() = runSuspending {
        val (parent, hasManyChild) = parentWithOneChild()

        val updated = client.mutateData(
            ModelMutation.update(hasManyChild.copyOfBuilder().parent(null).content("Child2-Updated").build())
        )

        updated.id shouldBe hasManyChild.id
        updated.content shouldBe "Child2-Updated"
        updated.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()

        delete(hasManyChild, parent)
    }

    @Test
    fun updateWithIncludesCanRemoveTheRelationship() = runSuspending {
        val (parent, hasManyChild) = parentWithOneChild()

        val updated = client.mutateData(
            ModelMutation.update<HasManyChild, HasManyChildPath>(
                hasManyChild.copyOfBuilder().parent(null).content("Child2-Updated").build()
            ) {
                includes(it.parent)
            }
        )

        updated.id shouldBe hasManyChild.id
        updated.content shouldBe "Child2-Updated"
        updated.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()

        delete(hasManyChild, parent)
    }

    // ── Delete ──────────────────────────────────────────────────────────

    @Test
    fun deleteWithNoIncludes() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        client.mutateData(ModelMutation.create(hasOneChild))
        val parent = Parent.builder().parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(parent))
        val hasManyChild = HasManyChild.builder().content("Child2").parent(parent).build()
        client.mutateData(ModelMutation.create(hasManyChild))

        val deleted = client.mutateData(ModelMutation.delete(parent))

        // The relationships of a deleted model still resolve: deleting the parent does not cascade.
        deleted.id shouldBe parent.id
        deleted.parentChildId shouldBe hasOneChild.id
        val child = deleted.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()
        child.id shouldBe hasOneChild.id
        child.content shouldBe hasOneChild.content
        deleted.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages() shouldHaveSize 1

        delete(hasOneChild, hasManyChild)
    }

    @Test
    fun deleteWithIncludes() = runSuspending {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        client.mutateData(ModelMutation.create(hasOneChild))
        val parent = Parent.builder().parentChildId(hasOneChild.id).build()
        client.mutateData(ModelMutation.create(parent))
        val hasManyChild = HasManyChild.builder().content("Child2").parent(parent).build()
        client.mutateData(ModelMutation.create(hasManyChild))

        val deleted = client.mutateData(
            ModelMutation.delete<Parent, ParentPath>(parent) { includes(it.child, it.children) }
        )

        deleted.id shouldBe parent.id
        deleted.parentChildId shouldBe hasOneChild.id
        val child = deleted.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()
        child.id shouldBe hasOneChild.id
        child.content shouldBe hasOneChild.content
        deleted.children.shouldBeInstanceOf<LoadedModelList<HasManyChild>>().items shouldHaveSize 1

        delete(hasOneChild, hasManyChild)
    }

    // ── Fixtures ────────────────────────────────────────────────────────

    private data class TwoCandidates(
        val hasOneChild: HasOneChild,
        val hasOneChild2: HasOneChild,
        val parent: Parent,
        val hasManyChild: HasManyChild
    )

    /** A parent pointing at one has-one child, with a second it can be moved to, and one has-many child. */
    private suspend fun parentWithTwoCandidateChildren(): TwoCandidates {
        val hasOneChild = HasOneChild.builder().content("Child1").build()
        client.mutateData(ModelMutation.create(hasOneChild))
        val hasOneChild2 = HasOneChild.builder().content("Child2").build()
        client.mutateData(ModelMutation.create(hasOneChild2))
        val parent = Parent.builder().parentChildId(hasOneChild.id).build()
        val createdParent = client.mutateData(ModelMutation.create(parent))
        val hasManyChild = HasManyChild.builder().content("Child2").parent(parent).build()
        client.mutateData(ModelMutation.create(hasManyChild))
        return TwoCandidates(hasOneChild, hasOneChild2, createdParent, hasManyChild)
    }

    private suspend fun parentWithOneChild(): Pair<Parent, HasManyChild> {
        val parent = Parent.builder().build()
        client.mutateData(ModelMutation.create(parent))
        val hasManyChild = HasManyChild.builder().content("Child2").parent(parent).build()
        client.mutateData(ModelMutation.create(hasManyChild))
        return parent to hasManyChild
    }

    private suspend fun delete(vararg models: Model) {
        models.forEach { client.mutate(ModelMutation.delete(it)) }
    }
}
