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
package com.amplifyframework.storage.s3.client.internal.coordinator

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The process's own runtime, which clients and, later, the hold work find with an application context. */
@RunWith(RobolectricTestRunner::class)
class TransferRuntimeProcessTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun `the process's runtime is made once, and an installed one stands in for it until it stops`() =
        runTest(timeout = 30.seconds) {
            // Given: the process's runtime
            val context = ApplicationProvider.getApplicationContext<Context>()
            val process = TransferRuntime.get(context)

            // When: a test's runtime is installed, and then stops
            val installed = isolatedRuntime()
            TransferRuntime.install(installed)
            val whileInstalled = TransferRuntime.get(context)
            installed.shutdownForTests()

            // Then: every call gave one runtime: the process's, the installed one while it ran, then the process's
            TransferRuntime.get(context) shouldBeSameInstanceAs process
            whileInstalled shouldBeSameInstanceAs installed
        }
}
