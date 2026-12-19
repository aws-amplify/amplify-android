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
package com.amplifyframework.storage.s3.client.support

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.config.EngineFactory
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineBase
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineConfig
import aws.smithy.kotlin.runtime.http.engine.callContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * An HTTP engine behind a real SDK client: it records each request as the SDK hands it over, after every interceptor
 * and the signer, and answers it with [respond], which may suspend, to hold a request in flight, or throw.
 */
@OptIn(InternalApi::class)
internal class CapturingHttpEngine(
    private val respond: suspend (HttpRequest) -> HttpResponse = { HttpResponse(HttpStatusCode.OK) }
) : HttpClientEngineBase("capturing") {
    override val config: HttpClientEngineConfig = HttpClientEngineConfig.Default

    private val lock = ReentrantLock()
    private val received = mutableListOf<HttpRequest>()

    /** The requests received so far, oldest first. */
    val requests: List<HttpRequest>
        get() = lock.withLock { received.toList() }

    /** Whether the engine has shut down, as a managed engine does once its last client closes. */
    @Volatile
    var isShutDown = false
        private set

    override suspend fun roundTrip(context: ExecutionContext, request: HttpRequest): HttpCall {
        lock.withLock { received += request }
        // The call's own context, as every engine must give it, so the call ends with the SDK's complete() and a
        // managed engine can shut down once its last client closes.
        return HttpCall(request, respond(request), coroutineContext = callContext())
    }

    override fun shutdown() {
        isShutDown = true
    }

    /**
     * A factory that hands out this engine, so a client configured with `httpClient(managed())` shares and closes it
     * as it does the SDK's default engine, instead of leaving it to its caller.
     */
    fun managed(): EngineFactory<HttpClientEngineConfig.Builder, CapturingHttpEngine> =
        object : EngineFactory<HttpClientEngineConfig.Builder, CapturingHttpEngine> {
            override val engineConstructor: (HttpClientEngineConfig.Builder.() -> Unit) -> CapturingHttpEngine =
                { this@CapturingHttpEngine }
        }
}
