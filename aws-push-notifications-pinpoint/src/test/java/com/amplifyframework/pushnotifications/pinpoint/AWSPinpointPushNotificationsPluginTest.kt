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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.analytics.UserProfile
import com.amplifyframework.core.Action
import com.amplifyframework.core.Consumer
import com.amplifyframework.notifications.pushnotifications.NotificationContentProvider
import com.amplifyframework.notifications.pushnotifications.NotificationPayload
import com.amplifyframework.notifications.pushnotifications.PushNotificationResult
import com.amplifyframework.notifications.pushnotifications.PushNotificationsException
import com.amplifyframework.pinpoint.core.PinpointEndOfSupport
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
class AWSPinpointPushNotificationsPluginTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val pushNotificationsUtils = mockk<PushNotificationsUtils> {
        every { isAppInForeground() } returns false
        every { areNotificationsEnabled() } returns true
        justRun { showNotification(any(), any(), any()) }
    }
    private val plugin = AWSPinpointPushNotificationsPlugin { pushNotificationsUtils }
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

    @Test
    fun `handleNotificationReceived posts a notification without registering the device`() {
        configure()
        val pinpointPayload = NotificationPayload(
            NotificationContentProvider.FCM(
                mapOf(
                    PushNotificationsConstants.PINPOINT_NOTIFICATION_TITLE to "title",
                    PushNotificationsConstants.PINPOINT_NOTIFICATION_BODY to "body",
                    PushNotificationsConstants.PINPOINT_CAMPAIGN_CAMPAIGN_ID to "campaign",
                    PushNotificationsConstants.PINPOINT_CAMPAIGN_CAMPAIGN_ACTIVITY_ID to "activity"
                )
            )
        )
        var result: PushNotificationResult? = null

        plugin.handleNotificationReceived(pinpointPayload, { result = it }, { throw it })

        result shouldBe PushNotificationResult.NotificationPosted
        verify {
            pushNotificationsUtils.showNotification(
                "campaign:activity".hashCode(),
                withArg { it.title shouldBe "title" },
                AWSPinpointPushNotificationsActivity::class.java
            )
        }
    }

    @Test
    fun `configure deletes the legacy event database`() {
        val name = AWSPinpointPushNotificationsPlugin.LEGACY_DATABASE_NAME
        context.openOrCreateDatabase(name, 0, null).close()

        configure()

        context.getDatabasePath(name).exists() shouldBe false
    }

    private fun configure() = plugin.configure(JSONObject().put("appId", "appId").put("region", "us-east-1"), context)

    private fun assertEndOfSupport(block: (Consumer<PushNotificationsException>) -> Unit) {
        var error: PushNotificationsException? = null
        block { error = it }

        verify(exactly = 0) { onSuccess.call() }
        error.shouldNotBeNull()
        error!!.message shouldContain "October 30, 2026"
        error!!.recoverySuggestion shouldBe PinpointEndOfSupport.PUSH_NOTIFICATIONS_RECOVERY_SUGGESTION
    }
}
