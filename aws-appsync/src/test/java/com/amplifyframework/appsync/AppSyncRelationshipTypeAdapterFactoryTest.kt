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

import com.amplifyframework.AmplifyException
import com.amplifyframework.core.model.LazyModelList
import com.amplifyframework.core.model.LoadedModelReference
import com.amplifyframework.core.model.Model
import com.amplifyframework.core.model.ModelProvider
import com.amplifyframework.core.model.temporal.Temporal
import com.amplifyframework.testmodels.lazy.AmplifyModelProvider
import com.amplifyframework.testmodels.lazy.Blog
import com.amplifyframework.testmodels.lazy.Comment
import com.amplifyframework.testmodels.lazy.Post
import com.google.gson.reflect.TypeToken
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests the relationship fields a response leaves out, through [AppSyncGson] rather than in isolation, so
 * that the registration is covered too — a pass that is written correctly but never registered would pass
 * any test that invoked it directly.
 */
@RunWith(RobolectricTestRunner::class)
class AppSyncRelationshipTypeAdapterFactoryTest {

    private val loader = RecordingModelLoader { AppSyncModelPage(emptyList<Model>(), null) }

    private val gson = gsonFor(AmplifyModelProvider.getInstance())

    private fun gsonFor(provider: ModelProvider) = AppSyncGson(
        loader = loader,
        schemaRegistry = AppSyncSchemaRegistry { provider }
    ).gson

    /** The filter the lazy list built for itself, as the request carries it. */
    private fun sentFilter() = gson.toJson(loader.requests.single().variables["filter"])

    @Test
    fun `a list the response left out becomes one that fetches it, keyed by the parent`() = runTest {
        val blog: Blog = gson.fromJson("""{"id":"b1","name":"My Blog"}""", Blog::class.java)

        val posts = blog.posts.shouldBeInstanceOf<AppSyncLazyModelList<Post>>()
        // Nothing is fetched until the caller asks: the point of the field is that it defers.
        loader.calls shouldBe 0

        posts.fetchPage()

        loader.requests.single().query shouldContain "listPosts"
        sentFilter() shouldContain """"blogPostsId":{"eq":"b1"}"""
    }

    @Test
    fun `a related model the response left out is already loaded, holding null`() = runTest {
        val post: Post = gson.fromJson("""{"id":"p1","name":"My Post"}""", Post::class.java)

        // Loaded rather than lazy: there is no key to fetch by, so the absence is the answer.
        post.blog.shouldBeInstanceOf<LoadedModelReference<Blog>>().value.shouldBeNull()
        loader.calls shouldBe 0
    }

    @Test
    fun `a relationship the response carried is left as it arrived`() {
        val post: Post = gson.fromJson(
            """
            {"id":"p1","name":"My Post","blog":{"id":"b1"},"comments":{"items":[{"id":"c1","text":"hi"}]}}
            """.trimIndent(),
            Post::class.java
        )

        post.comments.shouldBeInstanceOf<AppSyncLoadedModelList<Comment>>().items.single().text shouldBe "hi"
        post.blog.shouldBeInstanceOf<AppSyncLazyModelReference<Blog>>()
            .getIdentifier() shouldContainExactly mapOf("id" to "b1")
    }

    @Test
    fun `a composite key parent keys its list by every identifying value, in order`() = runTest {
        val gson = gsonFor(FixtureModelProvider(setOf(Order::class.java, OrderItem::class.java)))

        val order: Order = gson.fromJson("""{"customerId":"c1","orderNumber":"o9"}""", Order::class.java)
        order.items.shouldBeInstanceOf<AppSyncLazyModelList<OrderItem>>().fetchPage()

        val filter = gson.toJson(loader.requests.single().variables["filter"])
        filter shouldContain """"orderCustomerId":{"eq":"c1"}"""
        filter shouldContain """"orderOrderNumber":{"eq":"o9"}"""
    }

    @Test
    fun `each of two lists of the same child type is keyed by its own foreign key`() = runTest {
        val gson = gsonFor(FixtureModelProvider(setOf(Author::class.java, Book::class.java)))

        val author: Author = gson.fromJson("""{"id":"a1"}""", Author::class.java)

        author.writtenBooks.shouldBeInstanceOf<AppSyncLazyModelList<Book>>().fetchPage()
        author.editedBooks.shouldBeInstanceOf<AppSyncLazyModelList<Book>>().fetchPage()

        val (written, edited) = loader.requests.map { gson.toJson(it.variables["filter"]) }
        // Each list is found by the child field its own association names, so neither carries the other's
        // key: a list keyed by the wrong one would answer with books related the wrong way round.
        written shouldContain """"authorWrittenBooksId":{"eq":"a1"}"""
        written shouldNotContain "authorEditedBooksId"
        edited shouldContain """"authorEditedBooksId":{"eq":"a1"}"""
        edited shouldNotContain "authorWrittenBooksId"
    }

    @Test
    fun `a parent whose key the response left out keeps a null list, rather than querying for every child`() {
        val blog: Blog = gson.fromJson("""{"name":"My Blog"}""", Blog::class.java)

        blog.posts.shouldBeNull()
        loader.calls shouldBe 0
    }

    @Test
    fun `a child the models do not describe is reported as a configuration error`() {
        val gson = gsonFor(FixtureModelProvider(setOf(Blog::class.java)))

        val error = shouldThrow<AppSyncInvalidConfigException> {
            gson.fromJson("""{"id":"b1","name":"My Blog"}""", Blog::class.java)
        }

        error.message shouldContain "Post"
    }

    @Test
    fun `a relationship only the parent declares is keyed by the child field it names`() = runTest {
        val gson = gsonFor(FixtureModelProvider(setOf(Shelf::class.java, Volume::class.java)))

        val shelf: Shelf = gson.fromJson("""{"id":"s1"}""", Shelf::class.java)
        shelf.volumes.shouldBeInstanceOf<AppSyncLazyModelList<Volume>>().fetchPage()

        gson.toJson(loader.requests.single().variables["filter"]) shouldContain """"shelfVolumesId":{"eq":"s1"}"""
    }

    @Test
    fun `a relationship that cannot be identified is reported when the list is fetched, not when it is read`() =
        runTest {
            val gson = gsonFor(FixtureModelProvider(setOf(Tag::class.java, Entry::class.java)))

            val tag: Tag = gson.fromJson("""{"id":"t1"}""", Tag::class.java)

            val error =
                shouldThrow<AmplifyException> { tag.entries.shouldBeInstanceOf<LazyModelList<Entry>>().fetchPage() }
            val cause = error.cause.shouldBeInstanceOf<AppSyncInvalidConfigException>()
            cause.message shouldContain "Entry"
            cause.message shouldContain "Tag"
            loader.calls shouldBe 0
        }

    @Test
    fun `a composite key relationship only the parent declares is reported when the list is fetched`() = runTest {
        val gson = gsonFor(FixtureModelProvider(setOf(Warehouse::class.java, Crate::class.java)))

        val warehouse: Warehouse = gson.fromJson("""{"region":"r1","code":"c1"}""", Warehouse::class.java)

        val error = shouldThrow<AmplifyException> {
            warehouse.crates.shouldBeInstanceOf<LazyModelList<Crate>>().fetchPage()
        }
        error.cause.shouldBeInstanceOf<AppSyncInvalidConfigException>()
        loader.calls shouldBe 0
    }

    @Test
    fun `a relationship that cannot be identified reports its failure through the callback`() {
        val gson = gsonFor(FixtureModelProvider(setOf(Tag::class.java, Entry::class.java)))
        val tag: Tag = gson.fromJson("""{"id":"t1"}""", Tag::class.java)
        var reported: AmplifyException? = null

        tag.entries.shouldBeInstanceOf<LazyModelList<Entry>>().fetchPage({}, { reported = it })

        reported.shouldNotBeNull().cause.shouldBeInstanceOf<AppSyncInvalidConfigException>()
    }

    // ── Types with no relationships to fill ─────────────────────────────

    @Test
    fun `a type that is not a model is read as it would be without the pass`() {
        val value = gson.fromJson<Map<String, Any>>(
            """{"name":"x","count":2}""",
            object : TypeToken<Map<String, Any>>() {}.type
        )

        value shouldContainExactly mapOf("name" to "x", "count" to 2.0)
    }

    @Test
    fun `a type with an adapter of its own still reaches that adapter`() {
        gson.fromJson(""""2026-01-02"""", Temporal.Date::class.java) shouldBe Temporal.Date("2026-01-02")
    }
}
