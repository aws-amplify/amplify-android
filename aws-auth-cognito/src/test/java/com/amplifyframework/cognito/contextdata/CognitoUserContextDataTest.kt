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
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.cognito.contextdata.DeviceDataCollector.Companion.DEVICE_AGENT
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotBeEmpty
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class CognitoUserContextDataTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var now = 1_000L

    private fun contextData(userPoolId: String = POOL_ID, clientId: String = CLIENT_ID) = CognitoUserContextData(
        context = context,
        userPoolId = userPoolId,
        userPoolClientId = clientId,
        dispatcher = Dispatchers.Unconfined,
        clock = { now }
    )

    @Test
    fun `encodedData names the user and pool with the current time`() = runTest {
        val decoded = decodeContextData(contextData().encodedData("alice", "device-1").shouldNotBeNull())

        decoded.version shouldBe "ANDROID20171114"
        decoded.username shouldBe "alice"
        decoded.userPoolId shouldBe POOL_ID
        decoded.timestamp shouldBe "1000"
        decoded.contextData.getString(DEVICE_AGENT) shouldBe "device-1"
        decoded.contextData.getString("Platform") shouldBe "ANDROID"
    }

    @Test
    fun `encodedData is signed with the app client ID over the version and payload`() = runTest {
        val decoded = decodeContextData(contextData().encodedData("alice", "device-1").shouldNotBeNull())

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CLIENT_ID.toByteArray(), "HmacSHA256"))
        mac.update(decoded.version.toByteArray())
        val expected = Base64.getEncoder().encodeToString(mac.doFinal(decoded.payloadString.toByteArray()))

        decoded.signature.shouldNotBeEmpty()
        decoded.signature shouldBe expected
    }

    @Test
    fun `encodedData is stamped with the time of each call`() = runTest {
        val contextData = contextData()

        val first = decodeContextData(contextData.encodedData("alice").shouldNotBeNull())
        now = 2_000L
        val second = decodeContextData(contextData.encodedData("alice").shouldNotBeNull())

        first.timestamp shouldBe "1000"
        second.timestamp shouldBe "2000"
    }

    @Test
    fun `encodedData sends unknown for a null username`() = runTest {
        val decoded = decodeContextData(contextData().encodedData(null).shouldNotBeNull())

        decoded.username shouldBe "unknown"
    }

    @Test
    fun `encodedData sends a kept device ID for a null or empty one`() = runTest {
        val withNull = decodeContextData(contextData().encodedData("alice", null).shouldNotBeNull())
        val withEmpty = decodeContextData(contextData().encodedData("alice", "").shouldNotBeNull())

        val id = withNull.contextData.getString(DEVICE_AGENT)
        id shouldMatch Regex("[0-9a-f-]{36}:1000")
        withEmpty.contextData.getString(DEVICE_AGENT) shouldBe id
    }

    @Test
    fun `encodedData keeps the device ID the AWS SDK for Android stored`() = runTest {
        val legacy = context.getSharedPreferences("AWS.Cognito.ContextData", Context.MODE_PRIVATE)
        legacy.edit { putString("CognitoDeviceId", "legacy-id:1") }

        val first = decodeContextData(contextData().encodedData("alice").shouldNotBeNull())
        legacy.edit { clear() }
        val second = decodeContextData(contextData().encodedData("alice").shouldNotBeNull())

        first.contextData.getString(DEVICE_AGENT) shouldBe "legacy-id:1"
        second.contextData.getString(DEVICE_AGENT) shouldBe "legacy-id:1"
    }

    @Test
    fun `encodedData leaves the AWS SDK for Android's device ID in place`() = runTest {
        val legacy = context.getSharedPreferences("AWS.Cognito.ContextData", Context.MODE_PRIVATE)

        contextData().encodedData("alice")

        legacy.contains("CognitoDeviceId") shouldBe false
    }

    @Test
    fun `encodedData returns null for a blank user pool ID or app client ID`() = runTest {
        contextData(userPoolId = " ").encodedData("alice").shouldBeNull()
        contextData(clientId = "").encodedData("alice").shouldBeNull()
    }

    @Test
    fun `public constructor makes data`() = runTest {
        val contextData = CognitoUserContextData(context, POOL_ID, CLIENT_ID)

        val decoded = decodeContextData(contextData.encodedData("alice").shouldNotBeNull())

        decoded.userPoolId shouldBe POOL_ID
        contextData.userPoolClientId shouldBe CLIENT_ID
    }

    private companion object {
        const val POOL_ID = "us-east-1_EXAMPLE"
        const val CLIENT_ID = "client-id"
    }
}
