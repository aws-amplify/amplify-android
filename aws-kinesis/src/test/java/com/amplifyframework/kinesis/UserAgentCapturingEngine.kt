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
package com.amplifyframework.kinesis

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineBase
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineConfig
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.operation.ExecutionContext

/**
 * An HTTP engine that records the `User-Agent` of the first request the SDK hands it, after every interceptor has run,
 * then fails the call so nothing is sent.
 */
@OptIn(InternalApi::class)
internal class UserAgentCapturingEngine : HttpClientEngineBase("user-agent-capture") {
    override val config: HttpClientEngineConfig = HttpClientEngineConfig.Default

    @Volatile
    var userAgent: String? = null
        private set

    override suspend fun roundTrip(context: ExecutionContext, request: HttpRequest): HttpCall {
        if (userAgent == null) userAgent = request.headers["User-Agent"]
        throw UserAgentCapturedException()
    }

    class UserAgentCapturedException : RuntimeException("User-Agent captured")
}

/** The space-separated tokens of a `User-Agent` value, as a server reads them. */
internal fun String.userAgentTokens(): List<String> = split(' ').filter { it.isNotEmpty() }
