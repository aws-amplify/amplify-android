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

import com.amplifyframework.api.graphql.GraphQLRequest
import com.amplifyframework.api.graphql.PaginatedResult
import com.amplifyframework.api.graphql.model.ModelQuery
import com.amplifyframework.appsync.testutils.TestBackends
import com.amplifyframework.appsync.testutils.fetchAllPages
import com.amplifyframework.appsync.testutils.queryData
import com.amplifyframework.appsync.testutils.runSuspending
import com.amplifyframework.core.model.LazyModelList
import com.amplifyframework.core.model.LazyModelReference
import com.amplifyframework.core.model.LoadedModelList
import com.amplifyframework.core.model.LoadedModelReference
import com.amplifyframework.core.model.includes
import com.amplifyframework.datastore.generated.model.Blog
import com.amplifyframework.datastore.generated.model.Comment
import com.amplifyframework.datastore.generated.model.HasManyChild
import com.amplifyframework.datastore.generated.model.HasManyChild.HasManyChildIdentifier
import com.amplifyframework.datastore.generated.model.HasManyChildPath
import com.amplifyframework.datastore.generated.model.HasOneChild
import com.amplifyframework.datastore.generated.model.Parent
import com.amplifyframework.datastore.generated.model.ParentPath
import com.amplifyframework.datastore.generated.model.Post
import com.amplifyframework.datastore.generated.model.PostPath
import com.amplifyframework.datastore.generated.model.Project
import com.amplifyframework.datastore.generated.model.ProjectPath
import com.amplifyframework.datastore.generated.model.Team
import com.amplifyframework.datastore.generated.model.TeamPath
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
 * Lazy and eager (`includes`) loading of relationships returned by queries, against fixtures that were
 * written to the lazy-loading API once and are only read here.
 *
 * Ported from the `aws-api` plugin's `GraphQLLazyQueryInstrumentationTest`, which reads the same
 * fixtures. The fixture parent has 1001 children, more than one page, so loading them also exercises
 * pagination.
 */
class LazyQueryInstrumentationTest : DeviceFarmTestBase() {

    private var created: AmplifyAppSyncClient? = null

    // Built on first use rather than in a @Before, so a test skipped for want of config never builds one.
    private val client: AmplifyAppSyncClient
        get() = created ?: TestBackends.api(TestBackends.LAZY).apiKeyClient().also { created = it }

    @After
    fun tearDown() {
        created?.close()
    }

    @Test
    fun queryParentWithNoIncludes() = runSuspending {
        val parent = client.queryData(ModelQuery[Parent::class.java, Parent.ParentIdentifier(PARENT1_ID)])

        parent.parentChildId shouldBe HAS_ONE_CHILD1_ID
        val child = parent.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()
        child.id shouldBe HAS_ONE_CHILD1_ID
        child.content shouldBe "Child1"
        parent.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages() shouldHaveSize 1001
    }

    @Test
    fun queryParentWithIncludes() = runSuspending {
        val request = ModelQuery.get<Parent, ParentPath>(Parent::class.java, Parent.ParentIdentifier(PARENT1_ID)) {
            includes(it.child, it.children)
        }

        val parent = client.queryData(request)

        parent.parentChildId shouldBe HAS_ONE_CHILD1_ID
        val child = parent.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()
        child.id shouldBe HAS_ONE_CHILD1_ID
        child.content shouldBe "Child1"
        // An included list carries only its first page.
        parent.children.shouldBeInstanceOf<LoadedModelList<*>>().items shouldHaveSize 100
    }

    @Test
    fun queryListWithNoIncludes() = runSuspending {
        val result = client.queryData(ModelQuery.list(Parent::class.java, Parent.ID.beginsWith(PARENT_PREFIX)))

        result.hasNextResult() shouldBe false
        val parents = result.items.associateBy { it.id }
        parents.keys shouldBe setOf(PARENT1_ID, PARENT2_ID)

        val parent1 = parents.getValue(PARENT1_ID)
        parent1.parentChildId shouldBe HAS_ONE_CHILD1_ID
        lazyChild(parent1).content shouldBe "Child1"
        parent1.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages() shouldHaveSize 1001

        val parent2 = parents.getValue(PARENT2_ID)
        parent2.parentChildId shouldBe HAS_ONE_CHILD2_ID
        lazyChild(parent2).content shouldBe "Child2"
        parent2.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages().shouldBeEmpty()
    }

    @Test
    fun queryListWithIncludes() = runSuspending {
        val request = ModelQuery.list<Parent, ParentPath>(Parent::class.java, Parent.ID.beginsWith(PARENT_PREFIX)) {
            includes(it.child, it.children)
        }

        val result = client.queryData(request)

        result.hasNextResult() shouldBe false
        val parents = result.items.associateBy { it.id }
        parents.keys shouldBe setOf(PARENT1_ID, PARENT2_ID)
        loadedChild(parents.getValue(PARENT1_ID)).id shouldBe HAS_ONE_CHILD1_ID
        val parent2 = parents.getValue(PARENT2_ID)
        loadedChild(parent2).id shouldBe HAS_ONE_CHILD2_ID
        parent2.children.shouldBeInstanceOf<LoadedModelList<*>>().items.shouldBeEmpty()
    }

    @Test
    fun aListPagesThroughEveryResult() = runSuspending {
        // Pagination driven by the caller, through PaginatedResult, rather than by a lazy list.
        var request: GraphQLRequest<PaginatedResult<HasManyChild>>? =
            ModelQuery.list(HasManyChild::class.java, HasManyChild.ID.beginsWith(HAS_MANY_CHILD_PREFIX))
        val ids = mutableSetOf<String>()
        var pages = 0
        while (request != null) {
            val page = client.queryData(request)
            page.items.forEach { ids += it.id }
            pages++
            request = if (page.hasNextResult()) page.requestForNextResult else null
        }

        ids shouldHaveSize 1001
        (pages > 1) shouldBe true
    }

    @Test
    fun queryParentWithNoChildWithIncludes() = runSuspending {
        val request = ModelQuery.get<Parent, ParentPath>(
            Parent::class.java,
            Parent.ParentIdentifier(PARENT_WITH_NO_CHILDREN_ID)
        ) {
            includes(it.child, it.children)
        }

        val parent = client.queryData(request)

        parent.parentChildId.shouldBeNull()
        parent.child.shouldBeInstanceOf<LoadedModelReference<*>>().value.shouldBeNull()
        parent.children.shouldBeInstanceOf<LoadedModelList<*>>().items.shouldBeEmpty()
    }

    @Test
    fun queryParentWithNoChildWithNoIncludes() = runSuspending {
        val parent = client.queryData(
            ModelQuery[Parent::class.java, Parent.ParentIdentifier(PARENT_WITH_NO_CHILDREN_ID)]
        )

        parent.parentChildId.shouldBeNull()
        // With no foreign key there is nothing to load, so the reference arrives already loaded, empty.
        parent.child.shouldBeInstanceOf<LoadedModelReference<*>>().value.shouldBeNull()
        parent.children.shouldBeInstanceOf<LazyModelList<HasManyChild>>().fetchAllPages().shouldBeEmpty()
    }

    @Test
    fun queryChildBelongsToParentWithNoIncludes() = runSuspending {
        val child = client.queryData(
            ModelQuery[HasManyChild::class.java, HasManyChildIdentifier("${HAS_MANY_CHILD_PREFIX}1")]
        )

        val parent = child.parent.shouldBeInstanceOf<LazyModelReference<Parent>>().fetchModel().shouldNotBeNull()
        parent.id shouldBe PARENT1_ID
    }

    @Test
    fun queryChildBelongsToParentWithIncludes() = runSuspending {
        val request = ModelQuery.get<HasManyChild, HasManyChildPath>(
            HasManyChild::class.java,
            HasManyChildIdentifier("${HAS_MANY_CHILD_PREFIX}1")
        ) {
            includes(it.parent)
        }

        val child = client.queryData(request)

        child.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldNotBeNull().id shouldBe PARENT1_ID
    }

    @Test
    fun queryChildBelongsToNullParentWithNoIncludes() = runSuspending {
        val child = client.queryData(
            ModelQuery[HasManyChild::class.java, HasManyChildIdentifier(HAS_MANY_CHILD_NO_PARENT_ID)]
        )

        child.parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()
    }

    @Test
    fun queryListChildBelongsToNullParentWithNoIncludes() = runSuspending {
        val children = client.queryData(
            ModelQuery.list(HasManyChild::class.java, HasManyChild.ID.beginsWith(HAS_MANY_CHILD_NO_PARENT_ID))
        ).items.toList()

        children shouldHaveSize 1
        children[0].parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()
    }

    @Test
    fun queryListChildBelongsToNullParentWithIncludes() = runSuspending {
        val request = ModelQuery.list<HasManyChild, HasManyChildPath>(
            HasManyChild::class.java,
            HasManyChild.ID.beginsWith(HAS_MANY_CHILD_NO_PARENT_ID)
        ) {
            includes(it.parent)
        }

        val children = client.queryData(request).items.toList()

        children shouldHaveSize 1
        children[0].parent.shouldBeInstanceOf<LoadedModelReference<Parent>>().value.shouldBeNull()
    }

    @Test
    fun queryProjectAndLoadHasOneTeamWithNoIncludes() = runSuspending {
        val project = client.queryData(
            ModelQuery[Project::class.java, Project.ProjectIdentifier(PROJECT_ID, PROJECT_NAME)]
        )

        project.projectId shouldBe PROJECT_ID
        project.name shouldBe PROJECT_NAME
        val team = project.team.shouldBeInstanceOf<LazyModelReference<Team>>().fetchModel().shouldNotBeNull()
        team.teamId shouldBe TEAM_ID
        team.name shouldBe TEAM_NAME
        team.project.shouldBeInstanceOf<LazyModelReference<*>>()
    }

    @Test
    fun queryProjectAndLoadHasOneTeamWithIncludes() = runSuspending {
        val request = ModelQuery.get<Project, ProjectPath>(
            Project::class.java,
            Project.ProjectIdentifier(PROJECT_ID, PROJECT_NAME)
        ) {
            includes(it.team)
        }

        val project = client.queryData(request)

        project.projectId shouldBe PROJECT_ID
        project.name shouldBe PROJECT_NAME
        val team = project.team.shouldBeInstanceOf<LoadedModelReference<Team>>().value.shouldNotBeNull()
        team.teamId shouldBe TEAM_ID
        team.name shouldBe TEAM_NAME
        team.project.shouldBeInstanceOf<LazyModelReference<*>>()
    }

    @Test
    fun queryTeamAndLoadBelongsToProjectWithNoIncludes() = runSuspending {
        val team = client.queryData(ModelQuery[Team::class.java, Team.TeamIdentifier(TEAM_ID, TEAM_NAME)])

        team.teamId shouldBe TEAM_ID
        team.name shouldBe TEAM_NAME
        val project = team.project.shouldBeInstanceOf<LazyModelReference<Project>>().fetchModel().shouldNotBeNull()
        project.projectId shouldBe PROJECT_ID
        project.name shouldBe PROJECT_NAME
        project.team.shouldBeInstanceOf<LazyModelReference<*>>()
    }

    @Test
    fun queryTeamAndLoadBelongsToProjectWithIncludes() = runSuspending {
        val request = ModelQuery.get<Team, TeamPath>(Team::class.java, Team.TeamIdentifier(TEAM_ID, TEAM_NAME)) {
            includes(it.project)
        }

        val team = client.queryData(request)

        team.teamId shouldBe TEAM_ID
        team.name shouldBe TEAM_NAME
        val project = team.project.shouldBeInstanceOf<LoadedModelReference<Project>>().value.shouldNotBeNull()
        project.projectId shouldBe PROJECT_ID
        project.name shouldBe PROJECT_NAME
        project.team.shouldBeInstanceOf<LazyModelReference<*>>()
    }

    @Test
    fun queryWithMultiLevelIncludes() = runSuspending {
        val request = ModelQuery.get<Post, PostPath>(Post::class.java, Post.PostIdentifier(POST_ID, POST_TITLE)) {
            includes(it.blog.posts.blog.posts.comments, it.comments.post.blog.posts.comments)
        }

        val post = client.queryData(request)

        // Path 1: blog → posts → blog → posts → comments, each level loaded in the one response.
        val l1Blog = post.blog.shouldBeInstanceOf<LoadedModelReference<Blog>>().value.shouldNotBeNull()
        l1Blog.name shouldBe BLOG_NAME
        val l2Posts = l1Blog.posts.shouldBeInstanceOf<LoadedModelList<Post>>().items
        l2Posts shouldHaveSize 1
        l2Posts[0].title shouldBe POST_TITLE
        val l3Blog = l2Posts[0].blog.shouldBeInstanceOf<LoadedModelReference<Blog>>().value.shouldNotBeNull()
        l3Blog.name shouldBe BLOG_NAME
        val l4Posts = l3Blog.posts.shouldBeInstanceOf<LoadedModelList<Post>>().items
        l4Posts shouldHaveSize 1
        val l5Comments = l4Posts[0].comments.shouldBeInstanceOf<LoadedModelList<Comment>>().items
        l5Comments shouldHaveSize 1
        l5Comments[0].content shouldBe COMMENT_CONTENT

        // Path 2: comments → post → blog → posts → comments.
        val comments = post.comments.shouldBeInstanceOf<LoadedModelList<Comment>>().items
        comments shouldHaveSize 1
        val comment = comments[0]
        comment.content shouldBe COMMENT_CONTENT
        val commentPost = comment.post.shouldBeInstanceOf<LoadedModelReference<Post>>().value.shouldNotBeNull()
        commentPost.title shouldBe POST_TITLE
        val commentBlog = commentPost.blog.shouldBeInstanceOf<LoadedModelReference<Blog>>().value.shouldNotBeNull()
        commentBlog.name shouldBe BLOG_NAME
        val commentBlogPosts = commentBlog.posts.shouldBeInstanceOf<LoadedModelList<Post>>().items
        commentBlogPosts shouldHaveSize 1
        commentBlogPosts[0].comments.shouldBeInstanceOf<LoadedModelList<*>>().items shouldHaveSize 1
    }

    @Test
    fun queryWithChainedLazyLoads() = runSuspending {
        val post = client.queryData(ModelQuery[Post::class.java, Post.PostIdentifier(POST_ID, POST_TITLE)])

        // Path 1: every hop is a separate request, issued from the previous hop's lazy reference.
        val blog = post.blog.shouldBeInstanceOf<LazyModelReference<Blog>>().fetchModel().shouldNotBeNull()
        blog.name shouldBe BLOG_NAME
        val blogPosts = blog.posts.shouldBeInstanceOf<LazyModelList<Post>>().fetchAllPages()
        blogPosts shouldHaveSize 1
        blogPosts[0].title shouldBe POST_TITLE
        val blogPostBlog = blogPosts[0].blog.shouldBeInstanceOf<LazyModelReference<Blog>>()
            .fetchModel().shouldNotBeNull()
        blogPostBlog.name shouldBe BLOG_NAME
        val blogPostComments = blogPosts[0].comments
            .shouldBeInstanceOf<LazyModelList<Comment>>()
            .fetchAllPages()
        blogPostComments shouldHaveSize 1
        blogPostComments[0].content shouldBe COMMENT_CONTENT

        // Path 2: from the post's comments back up through the comment's post.
        val comments = post.comments
            .shouldBeInstanceOf<LazyModelList<Comment>>()
            .fetchAllPages()
        comments shouldHaveSize 1
        comments[0].content shouldBe COMMENT_CONTENT
        val commentPost = comments[0].post.shouldBeInstanceOf<LazyModelReference<Post>>().fetchModel().shouldNotBeNull()
        commentPost.title shouldBe POST_TITLE
        val commentPostBlog = commentPost.blog.shouldBeInstanceOf<LazyModelReference<Blog>>()
            .fetchModel().shouldNotBeNull()
        commentPostBlog.name shouldBe BLOG_NAME
        commentPost.comments
            .shouldBeInstanceOf<LazyModelList<Comment>>()
            .fetchAllPages() shouldHaveSize 1
    }

    private suspend fun lazyChild(parent: Parent) =
        parent.child.shouldBeInstanceOf<LazyModelReference<HasOneChild>>().fetchModel().shouldNotBeNull()

    private fun loadedChild(parent: Parent) =
        parent.child.shouldBeInstanceOf<LoadedModelReference<HasOneChild>>().value.shouldNotBeNull()

    private companion object {
        // Fixture ids written by the plugin's test suite; the prefix is historical, not a reference to
        // this class.
        const val PARENT_PREFIX = "GraphQLLazyQueryInstrumentationTest-Parent"
        const val PARENT1_ID = "GraphQLLazyQueryInstrumentationTest-Parent"
        const val PARENT2_ID = "GraphQLLazyQueryInstrumentationTest-Parent2"
        const val PARENT_WITH_NO_CHILDREN_ID = "GraphQLLazyQueryInstrumentationTest.ParentWithNoChildren"
        const val HAS_ONE_CHILD1_ID = "GraphQLLazyQueryInstrumentationTest-HasOneChild1"
        const val HAS_ONE_CHILD2_ID = "GraphQLLazyQueryInstrumentationTest-HasOneChild2"
        const val HAS_MANY_CHILD_PREFIX = "GraphQLLazyQueryInstrumentationTest-HasManyChild"
        const val HAS_MANY_CHILD_NO_PARENT_ID = "GraphQLLazyQueryInstrumentationTest.HasManyChildNoParent"
        const val PROJECT_ID = "GraphQLLazyQueryInstrumentationTest-Parent1"
        const val PROJECT_NAME = "Project 1"
        const val TEAM_ID = "GraphQLLazyQueryInstrumentationTest-Team1"
        const val TEAM_NAME = "Team 1"
        const val BLOG_NAME = "Blog 1"
        const val POST_ID = "GraphQLLazyQueryInstrumentationTest-Post1"
        const val POST_TITLE = "Post 1"
        const val COMMENT_CONTENT = "Comment 1"
    }
}
