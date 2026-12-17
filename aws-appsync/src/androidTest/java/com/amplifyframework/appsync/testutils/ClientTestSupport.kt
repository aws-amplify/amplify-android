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
package com.amplifyframework.appsync.testutils

import com.amplifyframework.api.graphql.GraphQLRequest
import com.amplifyframework.api.graphql.GraphQLResponse
import com.amplifyframework.appsync.AmplifyAppSyncClient
import com.amplifyframework.appsync.AppSyncException
import com.amplifyframework.appsync.SubscriptionEvent
import com.amplifyframework.core.model.LazyModelList
import com.amplifyframework.core.model.Model
import com.amplifyframework.core.model.PaginationToken
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Bounds the WebSocket handshake plus registration, so a test fails rather than hangs. */
internal val CONNECT_TIMEOUT = 30.seconds

/** Bounds the wait for a server-pushed event once the triggering mutation has been sent. */
internal val DELIVERY_TIMEOUT = 30.seconds

/**
 * Connected tests drive real network I/O on real threads, so a virtual-time test dispatcher is not
 * usable. Typed to Unit because JUnit rejects a test method that returns a value.
 */
internal fun runSuspending(body: suspend CoroutineScope.() -> Unit) = runBlocking { body() }

/**
 * A prefix unique to this test process. Several devices run the suites against the same backends at
 * once, so a subscription can receive models another device created; filtering on this prefix keeps
 * each device to its own.
 */
internal val RUN_ID: String = UUID.randomUUID().toString()

internal fun uniqueId() = "$RUN_ID-${UUID.randomUUID()}"

/** The response's data, failing on a transport failure, on GraphQL errors, or on absent data. */
internal fun <T> Result<GraphQLResponse<T>, AppSyncException>.data(): T {
    val response = shouldBeSuccess().data
    response.errors.shouldBeEmpty()
    return response.data.shouldNotBeNull()
}

internal suspend fun <T> AmplifyAppSyncClient.queryData(request: GraphQLRequest<T>): T = query(request).data()

internal suspend fun <T> AmplifyAppSyncClient.mutateData(request: GraphQLRequest<T>): T = mutate(request).data()

/**
 * Subscribes with [request], runs [trigger] once the subscription is registered, and returns the first
 * delivered value matching [matches].
 *
 * [trigger] runs only after registration: the service does not replay events from before it, so a
 * mutation sent earlier is one the subscriber can never observe, and the test would fail on a timeout
 * for the wrong reason. A data message carrying GraphQL errors fails the test immediately.
 */
internal suspend fun <T> AmplifyAppSyncClient.awaitSubscriptionData(
    request: GraphQLRequest<T>,
    timeout: Duration = DELIVERY_TIMEOUT,
    matches: (T) -> Boolean = { true },
    trigger: suspend () -> Unit
): T = coroutineScope {
    val connected = CompletableDeferred<Unit>()
    // A failure to subscribe fails this async, which cancels the scope and with it the waits below.
    val delivered = async {
        subscribe(request)
            .transform { event ->
                when (event) {
                    is SubscriptionEvent.Connected -> connected.complete(Unit)
                    is SubscriptionEvent.Data -> {
                        val response = event.response
                        if (response.hasErrors()) {
                            throw AssertionError("The subscription delivered errors: ${response.errors}")
                        }
                        response.data?.takeIf(matches)?.let { emit(it) }
                    }
                    SubscriptionEvent.Connecting -> Unit
                }
            }
            .first()
    }
    withTimeout(CONNECT_TIMEOUT) { connected.await() }
    trigger()
    withTimeout(timeout) { delivered.await() }
}

/** Fetches every page of a lazily-loaded list. */
internal suspend fun <M : Model> LazyModelList<M>.fetchAllPages(): List<M> {
    val results = mutableListOf<M>()
    var token: PaginationToken? = null
    do {
        val page = fetchPage(token)
        results += page.items
        token = page.nextToken
    } while (page.hasNextPage)
    return results
}
