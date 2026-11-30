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

import com.amplifyframework.analytics.AnalyticsEvent
import com.amplifyframework.analytics.AnalyticsException
import com.amplifyframework.analytics.AnalyticsProperties
import com.amplifyframework.pinpoint.core.PinpointEndOfSupport
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.Test

@Suppress("DEPRECATION")
class AWSPinpointAnalyticsPluginTest {
    private val plugin = AWSPinpointAnalyticsPlugin()

    @Test
    fun `identifyUser throws`() {
        shouldThrowEndOfSupport { plugin.identifyUser("user", null) }
    }

    @Test
    fun `recordEvent by name throws`() {
        shouldThrowEndOfSupport { plugin.recordEvent("event") }
    }

    @Test
    fun `recordEvent with event throws`() {
        val event = AnalyticsEvent.builder().name("event").addProperty("key", "value").build()
        shouldThrowEndOfSupport { plugin.recordEvent(event) }
    }

    @Test
    fun `registerGlobalProperties throws`() {
        val properties = AnalyticsProperties.builder().add("key", "value").build()
        shouldThrowEndOfSupport { plugin.registerGlobalProperties(properties) }
    }

    @Test
    fun `unregisterGlobalProperties throws`() {
        shouldThrowEndOfSupport { plugin.unregisterGlobalProperties("key") }
    }

    @Test
    fun `flushEvents throws`() {
        shouldThrowEndOfSupport { plugin.flushEvents() }
    }

    @Test
    fun `enable and disable do not throw`() {
        plugin.enable()
        plugin.disable()
    }

    private fun shouldThrowEndOfSupport(block: () -> Unit) {
        val exception = shouldThrow<AnalyticsException>(block)
        exception.message shouldContain "October 30, 2026"
        exception.recoverySuggestion shouldBe PinpointEndOfSupport.ANALYTICS_RECOVERY_SUGGESTION
    }
}
