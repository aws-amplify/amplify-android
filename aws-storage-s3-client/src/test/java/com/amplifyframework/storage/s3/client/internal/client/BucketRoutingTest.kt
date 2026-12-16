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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.S3Bucket
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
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

/** Where a resolved bucket's requests go, through real SDK clients and a capturing engine; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class BucketRoutingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, a bucket in its region and one in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf(
            "photos" to S3BucketInfo("my-photos", "us-east-1"),
            "archive" to S3BucketInfo("my-archive", "eu-west-1")
        )
    )
    private val videos = S3Bucket.fromBucketInfo(S3BucketInfo("my-videos", "eu-west-1"))

    @Test
    fun `a request through a resolved client goes to the bucket's host in its region, signed for that region`() =
        runTest(timeout = 10.seconds) {
            // Given
            val engine = CapturingHttpEngine()
            val client = testClient(configuration, engine = engine)
            val buckets = client.core.context.buckets
            val cases = listOf(
                videos to "eu-west-1",
                S3Bucket.fromOutputs("archive") to "eu-west-1",
                S3Bucket.fromOutputs("photos") to "us-east-1",
                null to "us-east-1"
            )

            // When: one HeadObject for each bucket, through its scope's client, naming its scope's bucket
            val used = cases.map { (bucket, _) ->
                val scope = buckets.scope(bucket, accelerate = false)
                buckets.client(scope, accelerate = false).also { S3Call.HEAD.send(it, bucket = scope.bucket) }
            }

            // Then: each goes to its bucket's host in its region, signed for that region with the app's credentials;
            // a region's buckets share one SDK client, and none is s3Client
            engine.requests.map { it.host } shouldBe listOf(
                "my-videos.s3.eu-west-1.amazonaws.com",
                "my-archive.s3.eu-west-1.amazonaws.com",
                "my-photos.s3.us-east-1.amazonaws.com",
                "my-app-bucket.s3.us-east-1.amazonaws.com"
            )
            engine.requests.zip(cases).forEach { (request, case) ->
                withClue(case) {
                    request.authorization shouldContain "Credential=AKIDEXAMPLE/"
                    request.authorization shouldContain "/${case.second}/s3/aws4_request"
                }
            }
            used[1] shouldBeSameInstanceAs used[0]
            used[3] shouldBeSameInstanceAs used[2]
            used.forEach { it shouldNotBeSameInstanceAs client.s3Client }
        }

    @Test
    fun `an accelerated data request goes to the bucket's accelerate host, signed for the bucket's region`() =
        runTest(timeout = 10.seconds) {
            // Given
            val engine = CapturingHttpEngine()
            val buckets = testClient(configuration, engine = engine).core.context.buckets
            val cases = listOf(
                null to "us-east-1",
                S3Bucket.fromOutputs("archive") to "eu-west-1",
                videos to "eu-west-1"
            )

            // When: a PutObject and a GetObject for each bucket, through its scope's accelerated client
            val used = cases.map { (bucket, _) ->
                val scope = buckets.scope(bucket, accelerate = true)
                buckets.client(scope, accelerate = true).also {
                    S3Call.PUT.send(it, bucket = scope.bucket)
                    S3Call.GET.send(it, bucket = scope.bucket)
                }
            }

            // Then: both go to the bucket's accelerate host, signed for the bucket's region; eu-west-1's buckets share
            // one accelerated client, which isn't the plain one
            engine.requests.map { it.host } shouldBe listOf(
                "my-app-bucket.s3-accelerate.amazonaws.com",
                "my-app-bucket.s3-accelerate.amazonaws.com",
                "my-archive.s3-accelerate.amazonaws.com",
                "my-archive.s3-accelerate.amazonaws.com",
                "my-videos.s3-accelerate.amazonaws.com",
                "my-videos.s3-accelerate.amazonaws.com"
            )
            engine.requests.zip(cases.flatMap { listOf(it, it) }).forEach { (request, case) ->
                withClue(case) { request.authorization shouldContain "/${case.second}/s3/aws4_request" }
            }
            used[2] shouldBeSameInstanceAs used[1]
            used[1] shouldNotBeSameInstanceAs buckets.client(buckets.scope(videos, accelerate = false), false)
        }

    @Test
    fun `a default region other than us-east-1 is where null goes, and a us-east-1 bucket goes to us-east-1`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose default bucket is in eu-central-1, and a bucket in us-east-1
            val engine = CapturingHttpEngine()
            val client = testClient(AmplifyS3ClientConfiguration("eu-central-1", "my-app-bucket"), engine = engine)
            val buckets = client.core.context.buckets
            val photos = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "us-east-1"))

            // When: both are resolved, and a HeadObject is sent for each through its scope's client
            val scopes = listOf(null, photos).map { buckets.scope(it, accelerate = false) }
            scopes.forEach { S3Call.HEAD.send(buckets.client(it, accelerate = false), bucket = it.bucket) }

            // Then: null is the default bucket in eu-central-1, and each request goes to its bucket's host in its
            // region, signed for that region, so the client built for eu-central-1 doesn't answer for us-east-1
            scopes[0] shouldBe ScopeKey.of("my-app-bucket", "eu-central-1")
            engine.requests.map { it.host } shouldBe listOf(
                "my-app-bucket.s3.eu-central-1.amazonaws.com",
                "my-photos.s3.us-east-1.amazonaws.com"
            )
            engine.requests[0].authorization shouldContain "/eu-central-1/s3/aws4_request"
            engine.requests[1].authorization shouldContain "/us-east-1/s3/aws4_request"
        }

    @Test
    fun `the client's useAccelerateEndpoint changes neither the scope nor the SDK client a request API gets`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with acceleration on, whose default bucket's name has dots
            val engine = CapturingHttpEngine()
            val buckets = testClient(
                configuration.copy(bucket = "my.app.bucket"),
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            ).core.context.buckets

            // When: null is resolved as a request API resolves it, without acceleration, and a HeadObject is sent
            val scope = buckets.scope(null, accelerate = false)
            S3Call.HEAD.send(buckets.client(scope, accelerate = false), bucket = scope.bucket)

            // Then: nothing refused the dotted name, and the request went path-style to the regional host
            engine.requests.single().host shouldBe "s3.us-east-1.amazonaws.com"
            engine.requests.single().url.path.encoded shouldBe "/my.app.bucket/a.txt"
        }

    @Test
    fun `a resolved scope finds the client's registered context, however the bucket is spelled`() {
        // Given: a client whose buckets entry's name has a precomposed é, registered in a runtime of its own
        val composed = "caf${Char(0x00E9)}-uploads"
        val decomposed = "cafe${Char(0x0301)}-uploads"
        val runtime = isolatedRuntime()
        val registry = runtime.registry
        val client = testClient(
            configuration.copy(buckets = mapOf("uploads" to S3BucketInfo(composed, "eu-west-1"))),
            runtime = runtime
        )
        val buckets = client.core.context.buckets

        // When / Then: null, the entry and its bucket in either spelling route to the client's context; a bucket
        // that isn't configured routes to none
        listOf(
            null,
            S3Bucket.fromOutputs("uploads"),
            S3Bucket.fromBucketInfo(S3BucketInfo(composed, "eu-west-1")),
            S3Bucket.fromBucketInfo(S3BucketInfo(decomposed, "eu-west-1"))
        ).forEach { bucket ->
            withClue(bucket) {
                registry.contexts(buckets.scope(bucket, accelerate = false)).single() shouldBeSameInstanceAs
                    client.core.context
            }
        }
        registry.contexts(buckets.scope(videos, accelerate = false)).shouldBeEmpty()
    }
}
