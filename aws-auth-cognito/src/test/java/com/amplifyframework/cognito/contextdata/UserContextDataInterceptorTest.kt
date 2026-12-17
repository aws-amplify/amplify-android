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
import androidx.test.core.app.ApplicationProvider
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ConfirmForgotPasswordRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ConfirmSignUpRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ForgotPasswordRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.GetUserRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.InitiateAuthRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ResendConfirmationCodeRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.RespondToAuthChallengeRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.SignUpRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.UserContextDataType
import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.cognito.contextdata.DeviceDataCollector.Companion.DEVICE_AGENT
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class UserContextDataInterceptorTest {
    private val contextData = CognitoUserContextData(
        context = ApplicationProvider.getApplicationContext<Context>(),
        userPoolId = POOL_ID,
        userPoolClientId = CLIENT_ID,
        dispatcher = Dispatchers.Unconfined,
        clock = { 1_000L }
    )

    private suspend fun intercept(request: Any, deviceId: (suspend (String?) -> String?)? = null): Any {
        val context = mockk<RequestInterceptorContext<Any>> { every { this@mockk.request } returns request }
        return contextData.interceptor(deviceId).modifyBeforeSerialization(context)
    }

    private class Case(
        val name: String,
        val request: Any,
        val username: String,
        val read: (Any) -> UserContextDataType?
    )

    private val cases = listOf(
        Case(
            "InitiateAuth",
            InitiateAuthRequest {
                clientId = CLIENT_ID
                authParameters = mapOf("USERNAME" to "alice")
            },
            "alice"
        ) { (it as InitiateAuthRequest).userContextData },
        Case(
            "RespondToAuthChallenge",
            RespondToAuthChallengeRequest {
                clientId = CLIENT_ID
                challengeResponses = mapOf("USERNAME" to "bob")
            },
            "bob"
        ) { (it as RespondToAuthChallengeRequest).userContextData },
        Case(
            "SignUp",
            SignUpRequest {
                clientId = CLIENT_ID
                username = "carol"
            },
            "carol"
        ) { (it as SignUpRequest).userContextData },
        Case(
            "ConfirmSignUp",
            ConfirmSignUpRequest {
                clientId = CLIENT_ID
                username = "dan"
            },
            "dan"
        ) { (it as ConfirmSignUpRequest).userContextData },
        Case(
            "ForgotPassword",
            ForgotPasswordRequest {
                clientId = CLIENT_ID
                username = "erin"
            },
            "erin"
        ) { (it as ForgotPasswordRequest).userContextData },
        Case(
            "ConfirmForgotPassword",
            ConfirmForgotPasswordRequest {
                clientId = CLIENT_ID
                username = "frank"
            },
            "frank"
        ) { (it as ConfirmForgotPasswordRequest).userContextData },
        Case(
            "ResendConfirmationCode",
            ResendConfirmationCodeRequest {
                clientId = CLIENT_ID
                username = "grace"
            },
            "grace"
        ) { (it as ResendConfirmationCodeRequest).userContextData }
    )

    @Test
    fun `adds data for the named user to each request that takes it`() = runTest {
        cases.forEach { case ->
            withClue(case.name) {
                val result = intercept(case.request)

                val encoded = case.read(result)?.encodedData.shouldNotBeNull()
                val decoded = decodeContextData(encoded)
                decoded.username shouldBe case.username
                decoded.userPoolId shouldBe POOL_ID
            }
        }
    }

    @Test
    fun `leaves requests for another app client alone`() = runTest {
        cases.forEach { case ->
            withClue(case.name) {
                val request = when (val r = case.request) {
                    is InitiateAuthRequest -> r.copy { clientId = "other" }
                    is RespondToAuthChallengeRequest -> r.copy { clientId = "other" }
                    is SignUpRequest -> r.copy { clientId = "other" }
                    is ConfirmSignUpRequest -> r.copy { clientId = "other" }
                    is ForgotPasswordRequest -> r.copy { clientId = "other" }
                    is ConfirmForgotPasswordRequest -> r.copy { clientId = "other" }
                    is ResendConfirmationCodeRequest -> r.copy { clientId = "other" }
                    else -> error("unexpected request")
                }

                intercept(request) shouldBeSameInstanceAs request
            }
        }
    }

    @Test
    fun `leaves requests without user context data alone`() = runTest {
        val request = GetUserRequest { accessToken = "token" }

        intercept(request) shouldBeSameInstanceAs request
    }

    @Test
    fun `keeps encoded data the request already has`() = runTest {
        val request = SignUpRequest {
            clientId = CLIENT_ID
            username = "carol"
            userContextData = UserContextDataType { encodedData = "existing" }
        }

        intercept(request) shouldBeSameInstanceAs request
    }

    @Test
    fun `keeps the IP address the request carries`() = runTest {
        val request = SignUpRequest {
            clientId = CLIENT_ID
            username = "carol"
            userContextData = UserContextDataType { ipAddress = "192.0.2.1" }
        }

        val result = intercept(request) as SignUpRequest

        result.userContextData?.ipAddress shouldBe "192.0.2.1"
        result.userContextData?.encodedData.shouldNotBeNull()
    }

    @Test
    fun `sends unknown when the request names no user`() = runTest {
        val request = InitiateAuthRequest {
            clientId = CLIENT_ID
            authParameters = mapOf("REFRESH_TOKEN" to "token")
        }

        val result = intercept(request) as InitiateAuthRequest

        decodeContextData(result.userContextData?.encodedData.shouldNotBeNull()).username shouldBe "unknown"
    }

    @Test
    fun `sends the device ID the provider returns for the named user`() = runTest {
        val usernames = mutableListOf<String?>()
        val request = ForgotPasswordRequest {
            clientId = CLIENT_ID
            username = "erin"
        }

        val result = intercept(request) { username ->
            usernames += username
            "device-for-$username"
        } as ForgotPasswordRequest

        usernames shouldBe listOf("erin")
        val decoded = decodeContextData(result.userContextData?.encodedData.shouldNotBeNull())
        decoded.contextData.getString(DEVICE_AGENT) shouldBe "device-for-erin"
    }

    private companion object {
        const val POOL_ID = "us-east-1_EXAMPLE"
        const val CLIENT_ID = "client-id"
    }
}
