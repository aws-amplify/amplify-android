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

package com.amplifyframework.foundation.useragent

import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import com.amplifyframework.annotations.InternalAmplifyApi
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(InternalAmplifyApi::class)
class AmplifyUserAgentInterceptorTest {

    private val interceptor = AmplifyUserAgentInterceptor("amplify-test", "1.2.3", "2.40.0")

    @Test
    fun `lib token stays separate from the metrics token the SDK appends`() = runTest {
        val signed = interceptor.modifyBeforeSigning(contextWith("aws-sdk-kotlin/1.9.47 ua/2.1 md/amplify-test#1.2.3"))

        // The SDK's BusinessMetricsInterceptor appends its token after signing, with no separator
        val tokens = (signed.headers["User-Agent"] + "m/b,E").split(' ')

        tokens.count { it == "lib/amplify-android#2.40.0" } shouldBe 1
        tokens.count { it == "m/b,E" } shouldBe 1
        tokens.count { it == "md/amplify-test#1.2.3" } shouldBe 1
    }

    @Test
    fun `lib token is added once across attempts`() = runTest {
        val first = interceptor.modifyBeforeSigning(contextWith("aws-sdk-kotlin/1.9.47 md/amplify-test#1.2.3"))
        val retried = interceptor.modifyBeforeSigning(contextWith(first.headers["User-Agent"] + "m/b,E"))

        retried.headers["User-Agent"]!!.split(' ').count { it == "lib/amplify-android#2.40.0" } shouldBe 1
    }

    @Test
    fun `a prefix of the lib token does not count as the lib token`() = runTest {
        val signed = interceptor.modifyBeforeSigning(contextWith("aws-sdk-kotlin/1.9.47 lib/amplify-android#2.40.0.1"))

        signed.headers["User-Agent"]!!.split(' ').count { it == "lib/amplify-android#2.40.0" } shouldBe 1
    }

    @Test
    fun `a request without a user agent gets the lib token alone`() = runTest {
        val signed = interceptor.modifyBeforeSigning(contextWith(null))

        signed.headers["User-Agent"] shouldBe "lib/amplify-android#2.40.0 "
    }

    private fun contextWith(userAgent: String?): ProtocolRequestInterceptorContext<Any, HttpRequest> {
        val builder = HttpRequestBuilder()
        if (userAgent != null) builder.headers["User-Agent"] = userAgent
        val httpRequest = builder.build()
        return object : ProtocolRequestInterceptorContext<Any, HttpRequest> {
            override val executionContext = ExecutionContext()
            override val request: Any = Unit
            override val protocolRequest = httpRequest
        }
    }
}
