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
package com.amplifyframework.firehose

import aws.sdk.kotlin.services.firehose.FirehoseClient
import aws.sdk.kotlin.services.firehose.model.PutRecordBatchRequest
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.collections.Attributes
import com.amplifyframework.foundation.useragent.AmplifyUserAgentInterceptor
import com.amplifyframework.kinesis.BuildConfig
import com.amplifyframework.kinesis.UserAgentCapturingEngine
import com.amplifyframework.kinesis.userAgentTokens
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AmplifyFirehoseClientUserAgentTest {

    @Test
    fun `user agent header contains firehose and amplify metadata`() = runTest {
        val engine = UserAgentCapturingEngine()

        val firehoseClient = FirehoseClient {
            region = "us-east-1"
            credentialsProvider = object : CredentialsProvider {
                override suspend fun resolve(attributes: Attributes) = Credentials("fake-access-key", "fake-secret-key")
            }
            interceptors += AmplifyUserAgentInterceptor("amplify-firehose", BuildConfig.VERSION_NAME)
            httpClient = engine
        }

        val request = PutRecordBatchRequest {
            deliveryStreamName = "test-stream"
            records = listOf(
                aws.sdk.kotlin.services.firehose.model.Record {
                    data = "test".toByteArray()
                }
            )
        }
        try {
            firehoseClient.putRecordBatch(request)
        } catch (_: Exception) {
            // Expected: the engine fails the call after capturing the header
        } finally {
            firehoseClient.close()
            engine.close()
        }

        // The SDK appends its metrics token (m/...) after the Amplify tokens; each must stay a token of its own
        val tokens = engine.userAgent.shouldNotBeNull().userAgentTokens()
        tokens.filter { it.startsWith("lib/") } shouldBe listOf("lib/amplify-android#${BuildConfig.VERSION_NAME}")
        tokens.count { it == "md/amplify-firehose#${BuildConfig.VERSION_NAME}" } shouldBe 1
    }
}
