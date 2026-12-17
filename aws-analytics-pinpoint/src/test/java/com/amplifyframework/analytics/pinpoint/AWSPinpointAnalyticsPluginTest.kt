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

package com.amplifyframework.analytics.pinpoint

import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.analytics.AnalyticsEvent
import com.amplifyframework.analytics.AnalyticsProperties
import com.amplifyframework.logging.Logger
import com.amplifyframework.pinpoint.core.PinpointEndOfSupport
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import io.mockk.verify
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
class AWSPinpointAnalyticsPluginTest {
    private val logger = mockk<Logger>(relaxed = true)
    private val plugin = AWSPinpointAnalyticsPlugin(null, logger)

    @Test
    fun `identifyUser logs the end of support`() {
        plugin.identifyUser("user", null)

        verifyLoggedEndOfSupport("Identifying users")
    }

    @Test
    fun `recordEvent by name logs the end of support`() {
        plugin.recordEvent("event")

        verifyLoggedEndOfSupport("Recording analytics events")
    }

    @Test
    fun `recordEvent with event logs the end of support`() {
        plugin.recordEvent(AnalyticsEvent.builder().name("event").addProperty("key", "value").build())

        verifyLoggedEndOfSupport("Recording analytics events")
    }

    @Test
    fun `registerGlobalProperties logs the end of support`() {
        plugin.registerGlobalProperties(AnalyticsProperties.builder().add("key", "value").build())

        verifyLoggedEndOfSupport("Registering global analytics properties")
    }

    @Test
    fun `unregisterGlobalProperties logs the end of support`() {
        plugin.unregisterGlobalProperties("key")

        verifyLoggedEndOfSupport("Unregistering global analytics properties")
    }

    @Test
    fun `flushEvents logs the end of support`() {
        plugin.flushEvents()

        verifyLoggedEndOfSupport("Flushing analytics events")
    }

    @Test
    fun `each operation is logged only once`() {
        repeat(3) { plugin.recordEvent("event") }
        plugin.flushEvents()

        verify(exactly = 2) { logger.error(any<String>()) }
    }

    @Test
    fun `enable and disable do nothing`() {
        plugin.enable()
        plugin.disable()

        verify(exactly = 0) { logger.error(any<String>()) }
    }

    @Test
    fun `configure deletes the legacy event database`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.openOrCreateDatabase(LEGACY_DATABASE_NAME, 0, null).close()

        plugin.configure(
            JSONObject().put("pinpointAnalytics", JSONObject().put("appId", "appId").put("region", "us-east-1")),
            context
        )

        context.getDatabasePath(LEGACY_DATABASE_NAME).exists() shouldBe false
    }

    private fun verifyLoggedEndOfSupport(operation: String) {
        verify {
            logger.error(
                withArg<String> {
                    it shouldContain "$operation is no longer supported"
                    it shouldContain PinpointEndOfSupport.ANALYTICS_RECOVERY_SUGGESTION
                }
            )
        }
    }
}
