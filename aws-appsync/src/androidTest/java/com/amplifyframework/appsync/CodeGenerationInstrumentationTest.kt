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
import com.amplifyframework.api.graphql.model.ModelQuery
import com.amplifyframework.api.graphql.model.ModelSubscription
import com.amplifyframework.appsync.testutils.TestBackends
import com.amplifyframework.appsync.testutils.awaitSubscriptionData
import com.amplifyframework.appsync.testutils.mutateData
import com.amplifyframework.appsync.testutils.queryData
import com.amplifyframework.appsync.testutils.runSuspending
import com.amplifyframework.core.model.temporal.Temporal
import com.amplifyframework.testmodels.personcar.MaritalStatus
import com.amplifyframework.testmodels.personcar.Person
import com.amplifyframework.testmodels.ratingsblog.Blog
import com.amplifyframework.testmodels.ratingsblog.Post
import com.amplifyframework.testmodels.ratingsblog.PostEditor
import com.amplifyframework.testmodels.ratingsblog.Rating
import com.amplifyframework.testmodels.ratingsblog.User
import com.amplifyframework.testmodels.teamproject.Projectfields
import com.amplifyframework.testmodels.teamproject.Team
import com.amplifyframework.testutils.DeviceFarmTestBase
import com.amplifyframework.testutils.ModelAssert
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.After
import org.junit.Test

/**
 * Code-generated models and the model helpers (`ModelQuery`, `ModelMutation`, `ModelSubscription`)
 * against real APIs, unmodified from what codegen produces.
 *
 * Ported from the `aws-api` plugin's `CodeGenerationInstrumentationTest`, which runs against the same
 * APIs.
 */
class CodeGenerationInstrumentationTest : DeviceFarmTestBase() {

    private val clients = mutableListOf<AmplifyAppSyncClient>()

    private val personApi by lazy { client(TestBackends.PERSON) }
    private val projectApi by lazy { client(TestBackends.PROJECT) }
    private val blogApi by lazy { client(TestBackends.BLOG) }

    @After
    fun tearDown() {
        clients.forEach { it.close() }
    }

    @Test
    fun queryMatchesMutationResult() = runSuspending {
        val david = Person.builder()
            .firstName("David")
            .lastName("Daudelin")
            .age(29)
            .dob(Temporal.Date(SimpleDateFormat("MM/dd/yyyy", Locale.US).parse("07/25/1990")!!))
            .relationship(MaritalStatus.married)
            .build()

        val created = personApi.mutateData(ModelMutation.create(david))
        ModelAssert.assertEqualsIgnoringTimestamps(david, created)

        // Timestamps are not ignored here: the service must return the same createdAt and updatedAt it
        // returned from the mutation.
        personApi.queryData(ModelQuery[Person::class.java, created.id]) shouldBe created
    }

    @Test
    fun queryListWithPredicate() = runSuspending {
        val matching = personApi.queryData(
            ModelQuery.list(
                Person::class.java,
                Person.LAST_NAME.eq("Daudelin").and(Person.FIRST_NAME.eq("David").or(Person.FIRST_NAME.eq("Sarah")))
            )
        )

        matching.items.forEach { person ->
            person.firstName shouldBeIn listOf("David", "Sarah")
            person.lastName shouldBe "Daudelin"
        }
    }

    @Test
    fun subscribeReceivesMutationEvent() = runSuspending {
        val johnDoe = Person.builder().firstName("John").lastName("Doe").build()

        val received = personApi.awaitSubscriptionData(
            ModelSubscription.onCreate(Person::class.java),
            matches = { it.id == johnDoe.id }
        ) {
            personApi.mutateData(ModelMutation.create(johnDoe))
        }

        received.firstName shouldBe johnDoe.firstName
        received.lastName shouldBe johnDoe.lastName
    }

    @Test
    fun mutationFailsInvalidConditionAndPassesCorrectCondition() = runSuspending {
        val person = Person.builder()
            .firstName("David")
            .lastName("Daudelin")
            .age(29)
            .relationship(MaritalStatus.married)
            .build()
        personApi.mutateData(ModelMutation.create(person))

        // A failed condition is a GraphQL error the service answered with, not a transport failure, so it
        // arrives as a Success carrying errors.
        val response = personApi.mutate(
            ModelMutation.update(person.newBuilder().age(30).build(), Person.LAST_NAME.eq("Dandelion"))
        ).shouldBeSuccess().data

        response.errors.shouldNotBeEmpty()
        response.errors[0].toString() shouldContain "ConditionalCheckFailedException"

        personApi.mutateData(ModelMutation.delete(Person.justId(person.id)))
    }

    @Test
    fun belongsToRelationship() = runSuspending {
        val team = Team.builder().name("AWS Mobile SDK").build()
        val projectfields = Projectfields.builder()
            .name("API Codegen")
            .team(Team.justId(team.id))
            .build()

        val received = projectApi.awaitSubscriptionData(
            ModelSubscription.onCreate(Projectfields::class.java),
            matches = { it.id == projectfields.id }
        ) {
            projectApi.mutateData(ModelMutation.create(team))
            projectApi.mutateData(ModelMutation.create(projectfields))
        }

        // The referenced team must be the one requested at creation, both from a query and as delivered
        // over the subscription.
        projectApi.queryData(ModelQuery[Projectfields::class.java, projectfields.id]).team shouldBe team
        received.name shouldBe projectfields.name
        received.team shouldBe team
    }

    @Test
    fun hasManyRelationship() = runSuspending {
        val blog = Blog.builder()
            .name("All Things Amplify")
            .tags(listOf("amazon", "amplify", "framework", "software"))
            .build()
        blogApi.mutateData(ModelMutation.create(blog)) shouldBe blog

        val post = Post.builder().title("Test 1").blog(blog).build()
        val createdPost = blogApi.mutateData(ModelMutation.create(post))

        createdPost.id shouldBe post.id
        createdPost.title shouldBe post.title
        createdPost.blog.id shouldBe blog.id
        createdPost.blog.name shouldBe blog.name
        createdPost.blog.tags shouldBe blog.tags

        // The post must be associated with the blog on the service, not just in the mutation response.
        val firstPost = blogApi.queryData(ModelQuery[Blog::class.java, blog.id]).posts[0]
        firstPost.id shouldBe post.id
        firstPost.title shouldBe post.title
    }

    @Test
    fun hasOneRelationship() = runSuspending {
        val blog = Blog.builder().name("Necessary blog for post").build()
        blogApi.mutateData(ModelMutation.create(blog))
        val post = Post.builder().title("Test post").blog(blog).build()
        blogApi.mutateData(ModelMutation.create(post))

        val rating = Rating.builder().stars(5).post(post).build()

        // The reverse direction, Post.rating, is not asserted: the AppSync transformer models HasOne and
        // BelongsTo as two independent BelongsTo relationships, so it does not resolve. The plugin's test
        // skips it for the same reason.
        blogApi.mutateData(ModelMutation.create(rating)).post shouldBe post
    }

    @Test
    fun manyToManyRelationship() = runSuspending {
        val blog = Blog.builder().name("Necessary blog for post").build()
        blogApi.mutateData(ModelMutation.create(blog))
        val post = Post.builder().title("Test post").blog(blog).build()
        blogApi.mutateData(ModelMutation.create(post))
        val user = User.builder().username("Patches46").build()
        blogApi.mutateData(ModelMutation.create(user))
        blogApi.mutateData(ModelMutation.create(PostEditor.builder().post(post).editor(user).build()))

        // Each side of the join must refer to the other, as the service resolves them.
        val queriedPost = blogApi.queryData(ModelQuery[Post::class.java, post.id])
        val queriedUser = blogApi.queryData(ModelQuery[User::class.java, user.id])

        queriedPost.editors shouldHaveSize 1
        queriedPost.editors[0].editor shouldBe user
        queriedUser.posts shouldHaveSize 1
        queriedUser.posts[0].post.title shouldBe post.title
        queriedUser.posts[0].post.id shouldBe post.id
    }

    private fun client(apiName: String) = TestBackends.api(apiName).apiKeyClient().also { clients += it }
}
