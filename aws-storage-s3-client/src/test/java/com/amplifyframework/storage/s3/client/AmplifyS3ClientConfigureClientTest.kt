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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.useragent.AmplifyUserAgentInterceptor
import com.amplifyframework.storage.s3.client.internal.client.RecordingCredentialsProvider
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.headTestObject
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What `configureClient` sees, what it may change, and what the client's own SDK clients keep of it. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class AmplifyS3ClientConfigureClientTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `it runs once, after the region, credentials and S3 Express setting, and before the user-agent interceptor`() {
        // Given: a configureClient that records what it sees, then adds an interceptor of its own
        var runs = 0
        var region: String? = null
        var credentials: CredentialsProvider? = null
        var expressAuthOff: Boolean? = null
        var accelerate: Boolean? = true
        var interceptorsBefore: List<HttpInterceptor>? = null
        val own = object : HttpInterceptor {}
        val options = AmplifyS3ClientOptions {
            configureClient {
                runs++
                region = this.region
                credentials = credentialsProvider
                expressAuthOff = disableS3ExpressSessionAuth
                accelerate = enableAccelerate
                interceptorsBefore = interceptors.toList()
                interceptors += own
            }
        }

        // When: the client is created, and makes its copy for another region
        val client = testClient(AmplifyS3ClientConfiguration("eu-west-1", "my-app-bucket"), options)
        val copy = client.core.context.clients.client("us-west-2", accelerate = false)

        // Then: one run, which saw the region, Amplify's recording credentials, S3 Express session auth off and no
        // interceptor yet; Amplify's interceptor follows the app's, once, and the copy keeps both in that order
        runs shouldBe 1
        region shouldBe "eu-west-1"
        credentials.shouldBeInstanceOf<RecordingCredentialsProvider>()
        expressAuthOff shouldBe true
        accelerate.shouldBeNull()
        interceptorsBefore.shouldBeEmpty()
        val interceptors = client.s3Client.config.interceptors
        interceptors shouldContain own
        interceptors.count { it is AmplifyUserAgentInterceptor } shouldBe 1
        interceptors.indexOf(own) shouldBeLessThan interceptors.indexOfFirst { it is AmplifyUserAgentInterceptor }
        copy.config.interceptors shouldBe interceptors
    }

    @Test
    fun `its settings win, and the client's own SDK clients keep them`() = runTest(timeout = 10.seconds) {
        // Given: a configureClient that sets credentials of its own, path-style addressing and the retries, and turns
        // S3 Express session auth back on, which a general purpose bucket's requests don't use
        val engine = CapturingHttpEngine()
        val override = object : CredentialsProvider {
            override suspend fun resolve(attributes: Attributes) = Credentials("AKIDOVERRIDE", "secret")
        }
        val options = AmplifyS3ClientOptions {
            configureClient {
                credentialsProvider = override
                forcePathStyle = true
                retryStrategy { maxAttempts = 5 }
                disableS3ExpressSessionAuth = false
            }
        }
        val client = testClient(options = options, engine = engine)
        val clients = client.core.context.clients
        val copy = clients.client("eu-west-1", accelerate = false)

        // When: s3Client, the client's own default-region client and its copy for eu-west-1 each send a HeadObject
        client.s3Client.headTestObject()
        clients.client("us-east-1", accelerate = false).headTestObject()
        copy.headTestObject()

        // Then: each is path-style, signed with the app's credentials for its own region, with Amplify's tokens once
        val requests = engine.requests
        val regions = listOf("us-east-1", "us-east-1", "eu-west-1")
        requests.map { it.host } shouldBe regions.map { "s3.$it.amazonaws.com" }
        requests.map { it.url.path.encoded } shouldBe List(3) { "/my-app-bucket/a.txt" }
        requests.zip(regions).forEach { (request, region) ->
            withClue(region) {
                request.authorization shouldContain "Credential=AKIDOVERRIDE/"
                request.authorization shouldContain "/$region/s3/aws4_request"
                assertAmplifyUserAgent(request.headers["User-Agent"])
            }
        }
        copy.config.retryStrategy.config.maxAttempts shouldBe 5
        client.s3Client.config.disableS3ExpressSessionAuth shouldBe false
        copy.config.disableS3ExpressSessionAuth shouldBe false
    }

    @Test
    fun `its retry settings apply to s3Client and to the client's own requests`() = runTest(timeout = 10.seconds) {
        // Given: S3 answering every request with 503, and a configureClient that allows 5 attempts, not 3
        val engine = CapturingHttpEngine { HttpResponse(HttpStatusCode.ServiceUnavailable) }
        val options = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 5 } } }
        val client = testClient(options = options, engine = engine)
        val copy = client.core.context.clients.client("eu-west-1", accelerate = false)

        // When: s3Client and the copy each send a HeadObject, which fails
        shouldThrow<S3Exception> { client.s3Client.headTestObject() }
        shouldThrow<S3Exception> { copy.headTestObject() }

        // Then: each was attempted 5 times
        engine.requests.map { it.host } shouldBe List(5) { "my-app-bucket.s3.us-east-1.amazonaws.com" } +
            List(5) { "my-app-bucket.s3.eu-west-1.amazonaws.com" }
    }

    @Test
    fun `it may not change the region or turn on acceleration`() {
        // Given: changes that move the region, clear it, turn on acceleration, or move the region and turn it on,
        // where the region is checked first
        val cases = listOf<Triple<S3Client.Config.Builder.() -> Unit, String, String>>(
            Triple(
                { region = "eu-west-1" },
                "configureClient changed the region from \"us-east-1\" to \"eu-west-1\".",
                "Set AmplifyS3ClientConfiguration.region instead."
            ),
            Triple(
                { region = null },
                "configureClient changed the region from \"us-east-1\" to null.",
                "Set AmplifyS3ClientConfiguration.region instead."
            ),
            Triple(
                { enableAccelerate = true },
                "configureClient turned on S3 Transfer Acceleration.",
                "Set AmplifyS3ClientOptions.useAccelerateEndpoint to accelerate uploads, downloads and URLs. For an " +
                    "accelerated S3Client, copy s3Client with withConfig { enableAccelerate = true }."
            ),
            Triple(
                {
                    region = "eu-west-1"
                    enableAccelerate = true
                },
                "configureClient changed the region from \"us-east-1\" to \"eu-west-1\".",
                "Set AmplifyS3ClientConfiguration.region instead."
            )
        )

        // When / Then: each is refused as validation
        cases.forEachIndexed { index, (change, message, suggestion) ->
            val error = shouldThrow<AmplifyS3ValidationException> {
                testClient(options = AmplifyS3ClientOptions { configureClient(change) })
            }
            withClue(index) {
                error.message shouldBe message
                error.recoverySuggestion shouldBe suggestion
            }
        }

        // And: the region set to itself, and acceleration turned off, are accepted
        val client = testClient(
            options = AmplifyS3ClientOptions {
                configureClient {
                    region = "us-east-1"
                    enableAccelerate = false
                }
            }
        )
        client.s3Client.config.region shouldBe "us-east-1"
    }
}
