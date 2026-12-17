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
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How the SDK puts a key into a request's path, which two of the resolver's key rules rest on; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class KeyEncodingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `the SDK sends dot segments as they are, and escapes the percent sign of a dot written percent-encoded`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose own requests reach a capturing engine, which sees the path the SDK signed, as the
            // HTTP engine gets it; and keys with dot segments, and with the %2E spellings OkHttp also resolves
            val engine = CapturingHttpEngine()
            val own = testClient(engine = engine).core.context.clients.client("us-east-1", accelerate = false)
            val sent = linkedMapOf(
                "a/../b.jpg" to "/a/../b.jpg",
                "a/./b.jpg" to "/a/./b.jpg",
                "a/%2E%2E/b.jpg" to "/a/%252E%252E/b.jpg",
                "a/.%2e/b.jpg" to "/a/.%252e/b.jpg"
            )

            // When: one HeadObject for each key
            sent.keys.forEach { S3Call.HEAD.send(own, key = it) }

            // Then: the SDK keeps "." and ".." segments, which OkHttp then resolves, though S3 signs the path as it is,
            // so the resolver refuses them; it escapes "%", so a key with a literal %2E has no dot segment on the wire
            engine.requests.map { it.url.path.encoded } shouldBe sent.values.toList()
        }

    @Test
    fun `the SDK sends an unpaired surrogate as a question mark, so different keys would name one object`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose own requests reach a capturing engine, and keys with a lone high surrogate, a lone
            // low one and a "?" where they are
            val engine = CapturingHttpEngine()
            val own = testClient(engine = engine).core.context.clients.client("us-east-1", accelerate = false)
            val keys = listOf("a/photo\uD800.jpg", "a/photo\uDC00.jpg", "a/photo?.jpg")

            // When: one HeadObject for each key
            keys.forEach { S3Call.HEAD.send(own, key = it) }

            // Then: all three requests name one key, so the resolver refuses an unpaired surrogate
            engine.requests.map { it.url.path.encoded } shouldBe List(3) { "/a/photo%3F.jpg" }
        }
}
