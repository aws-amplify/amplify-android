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

import com.amplifyframework.api.aws.GsonVariablesSerializer
import com.amplifyframework.api.graphql.GraphQLRequest
import com.amplifyframework.api.graphql.SimpleGraphQLRequest
import com.amplifyframework.appsync.testutils.CONNECT_TIMEOUT
import com.amplifyframework.appsync.testutils.TestBackends
import com.amplifyframework.appsync.testutils.TestCognito
import com.amplifyframework.appsync.testutils.awaitSubscriptionData
import com.amplifyframework.appsync.testutils.mutateData
import com.amplifyframework.appsync.testutils.queryData
import com.amplifyframework.appsync.testutils.runSuspending
import com.amplifyframework.testutils.Assets
import com.amplifyframework.testutils.DeviceFarmTestBase
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test

/**
 * Raw GraphQL documents, with no code-generated models, against the "Event App" schema of `Event` and
 * `Comment` types, deployed under one API per auth mode.
 *
 * Ported from the `aws-api` plugin's `GraphQLInstrumentationTest`, which runs against the same APIs.
 */
class RawDocumentInstrumentationTest : DeviceFarmTestBase() {

    private val clients = mutableListOf<AmplifyAppSyncClient>()

    @After
    fun tearDown() {
        clients.forEach { it.close() }
    }

    // ── API key ─────────────────────────────────────────────────────────

    @Test
    fun queryReturnsEvents() = runSuspending {
        val client = track(TestBackends.api(TestBackends.EVENTS_API_KEY).apiKeyClient())
        val eventId = client.createEvent()

        val events = client.queryData(request<EventList>("list-events.graphql"))

        // listEvents is unpaginated and other devices write to the same table, so only presence of the
        // event just created can be asserted, not the contents of the list.
        events.items.map { it.id } shouldContain eventId
    }

    @Test
    fun subscriptionReceivesMutationOverApiKey() = runSuspending {
        val client = track(TestBackends.api(TestBackends.EVENTS_API_KEY).apiKeyClient())

        subscriptionReceivesMutation(client, client)
    }

    @Test
    fun subscriptionOnOneClientReceivesMutationFromAnother() = runSuspending {
        // Two client instances, each with its own HTTP client and WebSocket: what one publishes, the
        // service delivers to the other. Nothing local connects them.
        val api = TestBackends.api(TestBackends.EVENTS_API_KEY)

        subscriptionReceivesMutation(subscriber = track(api.apiKeyClient()), publisher = track(api.apiKeyClient()))
    }

    // ── User Pools ──────────────────────────────────────────────────────

    @Test
    fun subscriptionReceivesMutationOverUserPools() = runSuspending {
        TestCognito.signIn()
        val client = userPoolsClient()

        subscriptionReceivesMutation(client, client)
    }

    @Test
    fun subscriptionWithUserPoolsFailsAsGuest() = runSuspending {
        TestCognito.signOut()
        val client = userPoolsClient()

        // With no signed-in user there is no token to send, so the subscription fails before reaching
        // the service, with an auth error rather than a connection error.
        // The flow emits Connecting before it tries to authorize, so collect until it terminates.
        val error = runCatching {
            withTimeout(CONNECT_TIMEOUT) {
                client.subscribe(onEventComment(UUID.randomUUID().toString())).first {
                    it !is SubscriptionEvent.Connecting
                }
            }
        }.exceptionOrNull()

        error.shouldBeInstanceOf<AppSyncAuthException>()
    }

    @Test
    fun aTokenTheServiceRejectsFailsAsUnauthorized() = runSuspending {
        val client = track(
            TestBackends.api(TestBackends.EVENTS_USER_POOLS).client(
                AppSyncAuthorization.Single(AppSyncClientAuthorizer.UserPools { "not-a-valid-token" })
            )
        )

        val error = client.query(request<EventList>("list-events.graphql")).shouldBeFailure().error

        error.shouldBeInstanceOf<AppSyncUnauthorizedException>()
    }

    // ── IAM ─────────────────────────────────────────────────────────────

    @Test
    fun subscriptionReceivesMutationOverIam() = runSuspending {
        // Signed in so the identity pool vends authenticated credentials; whether the pool allows guest
        // access is a property of the backend, not something this test should depend on.
        TestCognito.signIn()
        val client = track(
            TestBackends.api(TestBackends.EVENTS_IAM).client(
                AppSyncAuthorization.Single(AppSyncClientAuthorizer.Iam(TestCognito.credentialsProvider()))
            )
        )

        subscriptionReceivesMutation(client, client)
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    @Test
    fun aClosedClientFailsWithoutReachingTheService() = runSuspending {
        val client = track(TestBackends.api(TestBackends.EVENTS_API_KEY).apiKeyClient())
        client.queryData(request<EventList>("list-events.graphql"))

        client.close()

        client.query(request<EventList>("list-events.graphql")).shouldBeFailure().error
            .shouldBeInstanceOf<AppSyncInvalidConfigException>()
    }

    // ── Shared ──────────────────────────────────────────────────────────

    /**
     * Creates an event, subscribes to comments on it through [subscriber], posts a comment through
     * [publisher], and checks the comment arrives over the subscription.
     */
    private suspend fun subscriptionReceivesMutation(
        subscriber: AmplifyAppSyncClient,
        publisher: AmplifyAppSyncClient
    ) {
        val eventId = publisher.createEvent()

        val received = subscriber.awaitSubscriptionData(onEventComment(eventId)) {
            publisher.createComment(eventId)
        }

        received.content shouldBe COMMENT
    }

    private suspend fun userPoolsClient(): AmplifyAppSyncClient = track(
        TestBackends.api(TestBackends.EVENTS_USER_POOLS).client(
            AppSyncAuthorization.Single(AppSyncClientAuthorizer.UserPools { TestCognito.accessToken() })
        )
    )

    private suspend fun AmplifyAppSyncClient.createEvent(): String {
        val created = mutateData(
            request<Event>(
                "create-event.graphql",
                mapOf(
                    "name" to "Pizza Party",
                    "when" to "Tomorrow",
                    "where" to "Mario's Pizza Emporium",
                    "description" to "RSVP for the best possible pizza toppings."
                )
            )
        )

        created.name shouldBe "Pizza Party"
        created.`when` shouldBe "Tomorrow"
        created.where shouldBe "Mario's Pizza Emporium"
        created.description shouldBe "RSVP for the best possible pizza toppings."
        return created.id
    }

    private suspend fun AmplifyAppSyncClient.createComment(eventId: String) {
        val created = mutateData(
            request<Comment>(
                "create-comment.graphql",
                mapOf(
                    "eventId" to eventId,
                    "commentId" to UUID.randomUUID().toString(),
                    "content" to COMMENT,
                    "createdAt" to now()
                )
            )
        )

        created.content shouldBe COMMENT
    }

    private fun onEventComment(eventId: String) =
        request<Comment>("subscribe-event-comments.graphql", mapOf("eventId" to eventId))

    private fun track(client: AmplifyAppSyncClient) = client.also { clients += it }

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date())

    private inline fun <reified T> request(asset: String, variables: Map<String, Any> = emptyMap()): GraphQLRequest<T> =
        SimpleGraphQLRequest(Assets.readAsString(asset), variables, T::class.java, GsonVariablesSerializer())

    private data class Event(
        val id: String,
        val name: String,
        val `when`: String,
        val where: String,
        val description: String
    )

    private data class EventList(val items: List<Event>)

    private data class Comment(val content: String)

    private companion object {
        const val COMMENT = "It's going to be fun!"
    }
}
