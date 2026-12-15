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
package com.amplifyframework.storage.s3.client.shells

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.headTestObject
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What close does until its PR implements it; that PR deletes this file. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class CloseShellTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `close returns at once and leaves s3Client open`() = runTest(timeout = 10.seconds) {
        // Given
        val engine = CapturingHttpEngine()
        val client = testClient(engine = engine)

        // When: closed twice, which until the close PR changes nothing
        client.close()
        client.close()

        // Then: s3Client still sends, and the APIs still answer as their shells do
        client.s3Client.headTestObject()
        engine.requests.size shouldBe 1
        val error = client.listTransfers().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
        error.message shouldBe "listTransfers is not implemented yet."
    }
}
