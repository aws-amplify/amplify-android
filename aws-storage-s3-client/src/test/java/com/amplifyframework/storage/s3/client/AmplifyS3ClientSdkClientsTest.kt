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

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.headTestObject
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `s3Client` and the client's own SDK clients: the user agent, the endpoint, the copies and closing `s3Client`. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class AmplifyS3ClientSdkClientsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `every request carries Amplify's user-agent tokens once each`() = runTest(timeout = 10.seconds) {
        // Given
        val engine = CapturingHttpEngine()
        val client = testClient(engine = engine)
        val clients = client.core.context.clients

        // When: s3Client, the default-region client, a copy for another region and an accelerated copy each send one
        client.s3Client.headTestObject()
        clients.client("us-east-1", accelerate = false).headTestObject()
        clients.client("eu-west-1", accelerate = false).headTestObject()
        clients.client("us-east-1", accelerate = true).headTestObject()

        // Then: the final User-Agent, as sent, holds md/amplify-s3#<v> and lib/amplify-android#<v> once each
        engine.requests.size shouldBe 4
        engine.requests.forEach { assertAmplifyUserAgent(it.headers["User-Agent"]) }
    }

    @Test
    fun `an endpoint in the aws_endpointUrlS3 or aws_endpointUrl system property is ignored`() =
        runTest(timeout = 10.seconds) {
            // Given: the JVM settings the SDK's environment loader reads for an S3 endpoint, pointing elsewhere
            val properties = listOf("aws.endpointUrlS3", "aws.endpointUrl")
            val previous = properties.associateWith { System.getProperty(it) }
            properties.forEach { System.setProperty(it, "http://127.0.0.1:9") }
            try {
                val engine = CapturingHttpEngine()
                val client = testClient(engine = engine)

                // When: s3Client and the copy for another region each send a HeadObject
                client.s3Client.headTestObject()
                client.core.context.clients.client("eu-west-1", accelerate = false).headTestObject()

                // Then: no endpoint is set, and both requests go to S3
                client.s3Client.config.endpointUrl.shouldBeNull()
                engine.requests.map { it.host } shouldBe listOf(
                    "my-app-bucket.s3.us-east-1.amazonaws.com",
                    "my-app-bucket.s3.eu-west-1.amazonaws.com"
                )
            } finally {
                previous.forEach { (name, value) ->
                    if (value == null) System.clearProperty(name) else System.setProperty(name, value)
                }
            }
        }

    @Test
    fun `closing s3Client leaves the client's own requests working`() = runTest(timeout = 10.seconds) {
        // Given: SDK clients that share and close their engine as they do the SDK's default one
        val engine = CapturingHttpEngine()
        val client = testClient(options = AmplifyS3ClientOptions { configureClient { httpClient(engine.managed()) } })
        val clients = client.core.context.clients

        // When: the app closes s3Client
        client.s3Client.close()

        // Then: the engine stays open, held by the root copy, and the default-region client and a copy made after
        // the close both send
        engine.isShutDown shouldBe false
        clients.client("us-east-1", accelerate = false).headTestObject()
        clients.client("eu-west-1", accelerate = false).headTestObject()
        engine.requests.map { it.host } shouldBe listOf(
            "my-app-bucket.s3.us-east-1.amazonaws.com",
            "my-app-bucket.s3.eu-west-1.amazonaws.com"
        )
    }

    @Test
    fun `each region and acceleration setting gets one SDK client for its own host, none of them s3Client`() =
        runTest(timeout = 10.seconds) {
            // Given
            val engine = CapturingHttpEngine()
            val client = testClient(engine = engine)
            val clients = client.core.context.clients
            val pairs = listOf("us-east-1" to false, "us-east-1" to true, "eu-west-1" to false, "eu-west-1" to true)

            // When: each pair is looked up twice, and its client sends a HeadObject
            val first = pairs.map { (region, accelerate) -> clients.client(region, accelerate) }
            val second = pairs.map { (region, accelerate) -> clients.client(region, accelerate) }
            first.forEach { it.headTestObject() }

            // Then: one instance per pair, never s3Client, each configured for its own pair and signed for it with
            // the app's credentials
            first.zip(second).forEach { (made, found) -> found shouldBeSameInstanceAs made }
            first.toSet().size shouldBe 4
            first.forEach { it shouldNotBeSameInstanceAs client.s3Client }
            first.map { it.config.region to it.config.enableAccelerate } shouldBe pairs
            engine.requests.map { it.host } shouldBe listOf(
                "my-app-bucket.s3.us-east-1.amazonaws.com",
                "my-app-bucket.s3-accelerate.amazonaws.com",
                "my-app-bucket.s3.eu-west-1.amazonaws.com",
                "my-app-bucket.s3-accelerate.amazonaws.com"
            )
            engine.requests.zip(pairs).forEach { (request, pair) ->
                withClue(pair) {
                    request.authorization shouldContain "Credential=AKIDEXAMPLE/"
                    request.authorization shouldContain "/${pair.first}/s3/aws4_request"
                }
            }
        }

    @Test
    fun `two clients share no SDK client`() {
        // Given: two clients for the same bucket and region
        val first = testClient()
        val second = testClient()

        // When / Then: neither s3Client nor any copy is shared
        first.s3Client shouldNotBeSameInstanceAs second.s3Client
        listOf("us-east-1", "eu-west-1").forEach { region ->
            first.core.context.clients.client(region, accelerate = false) shouldNotBeSameInstanceAs
                second.core.context.clients.client(region, accelerate = false)
        }
    }
}
