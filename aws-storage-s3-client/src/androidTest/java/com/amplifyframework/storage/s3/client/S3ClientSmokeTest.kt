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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.listObjectsV2
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.core.configuration.AmplifyOutputs
import com.amplifyframework.core.configuration.AmplifyOutputsData
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith

/** The device suite's first test: a client built from the test backend's amplify_outputs.json reaches its bucket. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class S3ClientSmokeTest : S3DeviceTestBase() {
    /** `s3Client` lists a new, empty prefix, and each request carries Amplify's user-agent tokens once each. */
    @Test
    fun listsWithTheAmplifyUserAgent() = deviceTest {
        // Given: a client configured by fromAmplifyOutputs from the backend's file, whose SDK client records the
        // User-Agent of each request it sends, and a new prefix with nothing under it
        val recorder = UserAgentRecorder()
        val client = IntegClients.client { configureClient { interceptors += recorder } }
        val configuration = IntegClients.configuration
        val testPrefix = TestPrefix.create()

        // When: s3Client lists the prefix; the cleanup after it lists the prefix again and finds nothing to delete
        val page = testPrefix.cleaningUp(client.s3Client, configuration.bucket) {
            client.s3Client.listObjectsV2 {
                bucket = configuration.bucket
                prefix = testPrefix.value
            }
        }

        // Then: S3 lists nothing under the prefix
        page.keyCount shouldBe 0
        page.contents.orEmpty().shouldBeEmpty()
        page.prefix shouldBe testPrefix.value

        // and both listings, the test's and the cleanup's, carried md/amplify-s3#<v> and lib/amplify-android#<v> once
        // each, split on spaces, and the SDK's m/ token, which is added in modifyBeforeTransmit, so the recorder saw
        // the header the engine sent
        recorder.userAgents.size shouldBeGreaterThanOrEqual 2
        recorder.userAgents.forEach { userAgent ->
            assertAmplifyUserAgent(userAgent)
            withClue(userAgent) {
                userAgent.orEmpty().userAgentTokens().filter { it.startsWith("m/") }.shouldNotBeEmpty()
            }
        }

        // and fromAmplifyOutputs read the file's buckets and regions as Amplify's own parser does
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = AmplifyOutputsData.deserialize(context, AmplifyOutputs(IntegConfig.amplifyOutputs())).storage
        storage.shouldNotBeNull()
        configuration.region shouldBe storage.awsRegion
        configuration.bucket shouldBe storage.bucketName
        // V2's file lists no storage.buckets, so this compares two empty maps until a backend lists a second bucket.
        val named = storage.buckets.associate { it.name to S3BucketInfo(it.bucketName, it.awsRegion) }
        configuration.buckets shouldBe named
    }
}
