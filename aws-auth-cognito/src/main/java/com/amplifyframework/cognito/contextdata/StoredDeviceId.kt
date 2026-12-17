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

package com.amplifyframework.cognito.contextdata

import android.content.Context
import androidx.core.content.edit
import java.util.UUID

/**
 * The device ID [CognitoUserContextData] sends when the app gives none, kept in its own preferences file.
 *
 * On first use it copies the ID the AWS SDK for Android kept, so apps moving off that SDK keep their device ID, and
 * otherwise makes one in the same `UUID:millis` form. It never writes the legacy file: `AWSCognitoAuthPlugin` moves
 * that ID into its own store and deletes it on every launch, so an ID written there would change on each launch.
 */
internal object StoredDeviceId {
    private const val PREFS_NAME = "com.amplifyframework.cognito.contextdata"
    private const val DEVICE_ID_KEY = "deviceId"

    // The AWS SDK for Android's DeviceDataCollector, also read by AWSCognitoLegacyCredentialStore.
    private const val LEGACY_PREFS_NAME = "AWS.Cognito.ContextData"
    private const val LEGACY_DEVICE_ID_KEY = "CognitoDeviceId"

    /** Reads preferences from disk, so call it off the main thread. */
    @Synchronized
    fun get(context: Context, clock: () -> Long): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(DEVICE_ID_KEY, null)?.takeIf { it.isNotEmpty() }?.let { return it }

        val id = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(LEGACY_DEVICE_ID_KEY, null)
            ?.takeIf { it.isNotEmpty() }
            ?: "${UUID.randomUUID()}:${clock()}"
        prefs.edit { putString(DEVICE_ID_KEY, id) }
        return id
    }
}
