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

package com.amplifyframework.pushnotifications.pinpoint

import com.amplifyframework.analytics.UserProfile
import com.amplifyframework.core.Action
import com.amplifyframework.core.Consumer
import com.amplifyframework.notifications.pushnotifications.NotificationContentProvider
import com.amplifyframework.notifications.pushnotifications.NotificationPayload
import com.amplifyframework.notifications.pushnotifications.PushNotificationsException
import com.amplifyframework.pinpoint.core.PinpointEndOfSupport
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

@Suppress("DEPRECATION")
class AWSPinpointPushNotificationsPluginTest {
    private val plugin = AWSPinpointPushNotificationsPlugin()
    private val payload = NotificationPayload(NotificationContentProvider.FCM(mapOf("key" to "value")))
    private val onSuccess = mockk<Action>(relaxed = true)

    @Test
    fun `identifyUser fails`() {
        assertEndOfSupport { onError -> plugin.identifyUser("user", onSuccess, onError) }
    }

    @Test
    fun `identifyUser with profile fails`() {
        val profile = UserProfile.builder().name("name").build()
        assertEndOfSupport { onError -> plugin.identifyUser("user", profile, onSuccess, onError) }
    }

    @Test
    fun `registerDevice fails`() {
        assertEndOfSupport { onError -> plugin.registerDevice("token", onSuccess, onError) }
    }

    @Test
    fun `recordNotificationReceived fails`() {
        assertEndOfSupport { onError -> plugin.recordNotificationReceived(payload, onSuccess, onError) }
    }

    @Test
    fun `recordNotificationOpened fails`() {
        assertEndOfSupport { onError -> plugin.recordNotificationOpened(payload, onSuccess, onError) }
    }

    private fun assertEndOfSupport(block: (Consumer<PushNotificationsException>) -> Unit) {
        var error: PushNotificationsException? = null
        block { error = it }

        verify(exactly = 0) { onSuccess.call() }
        error.shouldNotBeNull()
        error!!.message shouldContain "October 30, 2026"
        error!!.recoverySuggestion shouldBe PinpointEndOfSupport.PUSH_NOTIFICATIONS_RECOVERY_SUGGESTION
    }
}
