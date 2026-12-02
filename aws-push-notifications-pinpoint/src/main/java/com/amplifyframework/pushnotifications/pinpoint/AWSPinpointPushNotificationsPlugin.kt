/*
 * Copyright 2023 Amazon.com, Inc. or its affiliates. All Rights Reserved.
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
import aws.sdk.kotlin.runtime.http.operation.customUserAgentMetadata
import aws.sdk.kotlin.services.pinpoint.PinpointClient
import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import com.amplifyframework.AmplifyException
import com.amplifyframework.analytics.UserProfile
import com.amplifyframework.annotations.InternalAmplifyApi
import com.amplifyframework.auth.CognitoCredentialsProvider
import com.amplifyframework.core.Action
import com.amplifyframework.core.Amplify
import com.amplifyframework.core.Consumer
import com.amplifyframework.core.category.CategoryType
import com.amplifyframework.core.configuration.AmplifyOutputsData
import com.amplifyframework.notifications.pushnotifications.NotificationPayload
import com.amplifyframework.notifications.pushnotifications.PushNotificationResult
import com.amplifyframework.notifications.pushnotifications.PushNotificationsException
import com.amplifyframework.notifications.pushnotifications.PushNotificationsPlugin
import com.amplifyframework.pinpoint.core.PinpointEndOfSupport
import com.amplifyframework.util.setHttpEngine
import kotlin.random.Random
import org.json.JSONObject

/**
 * The plugin implementation for Amazon Pinpoint in the Push Notifications category.
 *
 * AWS ended support for the Amazon Pinpoint engagement features, including endpoints and analytics, on
 * October 30, 2026. The Pinpoint APIs used to identify users, register devices and record notification events now
 * reject requests, so [identifyUser], [registerDevice], [recordNotificationReceived] and [recordNotificationOpened]
 * fail with a [PushNotificationsException]. Push notifications sent with AWS End User Messaging still arrive, and
 * [handleNotificationReceived] still displays them.
 */
@Deprecated("AWS ended support for Amazon Pinpoint on October 30, 2026.")
class AWSPinpointPushNotificationsPlugin internal constructor(
    private val createPushNotificationsUtils: (Context) -> PushNotificationsUtils
) : PushNotificationsPlugin<PinpointClient>() {

    constructor() : this({ context -> PushNotificationsUtils(context) })

    companion object {
        private val LOG = Amplify.Logging.logger(CategoryType.NOTIFICATIONS, "amplify:aws-push-notifications-pinpoint")
        private const val AWS_PINPOINT_PUSHNOTIFICATIONS_PLUGIN_KEY = "awsPinpointPushNotificationsPlugin"

        // Where the plugin queued notification events before support ended
        internal const val LEGACY_DATABASE_NAME = "awspushnotifications.db"
    }

    private lateinit var configuration: AWSPinpointPushNotificationsConfiguration

    private lateinit var pushNotificationsUtils: PushNotificationsUtils

    private lateinit var pinpointClient: PinpointClient

    @Throws(AmplifyException::class)
    override fun configure(pluginConfiguration: JSONObject?, context: Context) {
        try {
            configure(context, AWSPinpointPushNotificationsConfiguration.fromJson(pluginConfiguration))
        } catch (exception: Exception) {
            throw PushNotificationsException(
                "Failed to configure AWSPinpointPushNotificationsPlugin.",
                "Make sure your amplifyconfiguration.json is valid.",
                exception
            )
        }
    }

    @InternalAmplifyApi
    override fun configure(configuration: AmplifyOutputsData, context: Context) {
        configure(context, AWSPinpointPushNotificationsConfiguration.from(configuration))
    }

    private fun configure(context: Context, configuration: AWSPinpointPushNotificationsConfiguration) {
        LOG.warn(PinpointEndOfSupport.CONFIGURATION_WARNING)
        PinpointEndOfSupport.deleteDatabase(context, LEGACY_DATABASE_NAME)

        this.configuration = configuration
        pushNotificationsUtils = createPushNotificationsUtils(context)
        // Kept as the escape hatch: Pinpoint APIs outside the engagement features, such as SendMessages, still work.
        pinpointClient = createPinpointClient()
    }

    private fun createPinpointClient() = PinpointClient {
        setHttpEngine()
        region = configuration.region
        credentialsProvider = CognitoCredentialsProvider()
        interceptors += object : HttpInterceptor {
            override suspend fun modifyBeforeSerialization(context: RequestInterceptorContext<Any>): Any {
                context.executionContext.customUserAgentMetadata.add("pushnotifications", BuildConfig.VERSION_NAME)
                return super.modifyBeforeSerialization(context)
            }
        }
    }

    override fun identifyUser(userId: String, onSuccess: Action, onError: Consumer<PushNotificationsException>) =
        onError.accept(unsupported("Identifying users"))

    override fun identifyUser(
        userId: String,
        profile: UserProfile,
        onSuccess: Action,
        onError: Consumer<PushNotificationsException>
    ) = onError.accept(unsupported("Identifying users"))

    override fun registerDevice(token: String, onSuccess: Action, onError: Consumer<PushNotificationsException>) =
        onError.accept(unsupported("Registering devices with Amazon Pinpoint"))

    override fun recordNotificationReceived(
        payload: NotificationPayload,
        onSuccess: Action,
        onError: Consumer<PushNotificationsException>
    ) = onError.accept(unsupported("Recording notification events"))

    override fun recordNotificationOpened(
        payload: NotificationPayload,
        onSuccess: Action,
        onError: Consumer<PushNotificationsException>
    ) = onError.accept(unsupported("Recording notification events"))

    private fun unsupported(operation: String) = PushNotificationsException(
        PinpointEndOfSupport.unsupportedMessage(operation),
        PinpointEndOfSupport.PUSH_NOTIFICATIONS_RECOVERY_SUGGESTION
    )

    override fun shouldHandleNotification(payload: NotificationPayload) =
        PinpointNotificationPayload.isPinpointNotificationPayload(payload)

    override fun handleNotificationReceived(
        payload: NotificationPayload,
        onSuccess: Consumer<PushNotificationResult>,
        onError: Consumer<PushNotificationsException>
    ) {
        try {
            val pinpointPayload = PinpointNotificationPayload.fromNotificationPayload(payload)
                ?: throw Exception("message does not contain pinpoint push notification payload")

            val eventSourceType = EventSourceType.getEventSourceType(pinpointPayload)
            val eventSourceAttributes = eventSourceType.attributeParser.parseAttributes(pinpointPayload)
            val result = when {
                pushNotificationsUtils.isAppInForeground() -> PushNotificationResult.AppInForeground
                pinpointPayload.silentPush -> PushNotificationResult.Silent
                pushNotificationsUtils.areNotificationsEnabled() -> {
                    val notificationId = getNotificationRequestId(eventSourceAttributes, eventSourceType)
                    pushNotificationsUtils.showNotification(
                        notificationId,
                        pinpointPayload,
                        AWSPinpointPushNotificationsActivity::class.java
                    )
                    PushNotificationResult.NotificationPosted
                }
                else -> PushNotificationResult.OptedOut
            }
            onSuccess.accept(result)
        } catch (exception: Exception) {
            onError.accept(
                PushNotificationsException(
                    "Failed to handle push notification message.",
                    AmplifyException.REPORT_BUG_TO_AWS_SUGGESTION,
                    exception
                )
            )
        }
    }

    /**
     * @return a unique notification request ID that is given to the
     * NotificationManager for the notification. A random identifier
     * is generated in order to uniquely identify the notification
     * within the application.
     */
    private fun getNotificationRequestId(attributes: Map<String, String>, eventSourceType: EventSourceType): Int {
        // Adding a random unique identifier for direct sends. For a campaign,
        // use the eventSourceId and the activityId in order to prevent displaying
        // duplicate notifications from a campaign activity.
        val eventSourceId = attributes[eventSourceType.eventSourceIdAttributeKey]
        val activityId = attributes[eventSourceType.eventSourceActivityAttributeKey]
        return if (PushNotificationsConstants.DIRECT_CAMPAIGN_SEND == eventSourceId && activityId.isNullOrBlank()) {
            Random.nextInt()
        } else {
            "$eventSourceId:$activityId".hashCode()
        }
    }

    override fun getPluginKey() = AWS_PINPOINT_PUSHNOTIFICATIONS_PLUGIN_KEY

    override fun getEscapeHatch() = pinpointClient

    override fun getVersion() = BuildConfig.VERSION_NAME
}
