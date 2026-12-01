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

package com.amplifyframework.pinpoint.core

import android.content.Context
import com.amplifyframework.annotations.InternalAmplifyApi

/**
 * Error text for the Pinpoint plugin APIs that stopped working when AWS ended support for the Amazon Pinpoint
 * engagement features (endpoints and analytics) on October 30, 2026. The service rejects the UpdateEndpoint and
 * PutEvents calls these APIs relied on.
 */
@InternalAmplifyApi
object PinpointEndOfSupport {
    const val MIGRATION_GUIDE_URL = "https://docs.aws.amazon.com/pinpoint/latest/userguide/migrate.html"

    /**
     * Logged when a Pinpoint plugin is configured.
     */
    const val CONFIGURATION_WARNING =
        "AWS ended support for the Amazon Pinpoint engagement features, including endpoints and analytics, on " +
            "October 30, 2026. Recording events, identifying users and registering devices with Amazon Pinpoint " +
            "now fail. Use Amazon Kinesis for event collection, Amazon Connect Customer Profiles for user " +
            "profiles, and AWS End User Messaging to send push notifications. See $MIGRATION_GUIDE_URL"

    /**
     * Message for an API that can no longer reach Amazon Pinpoint.
     * @param operation What the API did, phrased as a noun, such as "Recording analytics events"
     */
    fun unsupportedMessage(operation: String) =
        "$operation is no longer supported. AWS ended support for the Amazon Pinpoint engagement features, " +
            "including endpoints and analytics, on October 30, 2026."

    const val ANALYTICS_RECOVERY_SUGGESTION =
        "Send events to Amazon Kinesis with AmplifyKinesisClient (com.amplifyframework:aws-kinesis) and store user " +
            "profiles in Amazon Connect Customer Profiles. See $MIGRATION_GUIDE_URL"

    const val PUSH_NOTIFICATIONS_RECOVERY_SUGGESTION =
        "Send push notifications to the device's FCM token with the SendMessages API of AWS End User Messaging, " +
            "and store user profiles in Amazon Connect Customer Profiles. See $MIGRATION_GUIDE_URL"

    /**
     * Deletes a database that a Pinpoint plugin used to queue events and endpoint updates. Once the service started
     * rejecting those requests the rows were never sent or removed, and no code reads them anymore.
     * @param context The application context
     * @param name The database file name
     */
    fun deleteDatabase(context: Context, name: String) {
        // Checking first keeps this to one file check on every launch after the database is gone
        if (context.getDatabasePath(name).exists()) {
            context.deleteDatabase(name)
        }
    }
}
