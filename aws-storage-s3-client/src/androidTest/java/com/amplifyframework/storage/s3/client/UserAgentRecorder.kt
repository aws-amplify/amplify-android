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
package com.amplifyframework.storage.s3.client

import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Records the `User-Agent` of each request as it is sent, through `configureClient { interceptors += recorder }`.
 * `readBeforeTransmit` runs after every interceptor's modify hooks, the SDK's metrics token included, just before the
 * engine, so it sees the header the engine sends.
 */
internal class UserAgentRecorder : HttpInterceptor {
    private val lock = ReentrantLock()
    private val recorded = mutableListOf<String?>()

    /** One entry per attempt, oldest first; null for a request without the header. */
    val userAgents: List<String?>
        get() = lock.withLock { recorded.toList() }

    override fun readBeforeTransmit(context: ProtocolRequestInterceptorContext<Any, HttpRequest>) {
        val userAgent = context.protocolRequest.headers["User-Agent"]
        lock.withLock { recorded += userAgent }
    }
}
