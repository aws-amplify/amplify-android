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
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * User context data for Amazon Cognito threat protection (advanced security), for the user pool requests your app
 * sends itself. It replaces `UserContextDataProvider.getEncodedContextData` from the AWS SDK for Android.
 *
 * Make one for your user pool and app client. If your app sends its requests with the AWS SDK for Kotlin, add
 * [interceptor] to the `CognitoIdentityProviderClient` once, and each of that app client's requests that takes the
 * data gets it. Otherwise call [encodedData] for each request.
 *
 * `AWSCognitoAuthPlugin` already adds this data to the requests it sends.
 *
 * Experimental: any release may change it.
 *
 * @param context Any context; the application context is kept.
 * @param userPoolId The user pool ID, such as `us-east-1_EXAMPLE`.
 * @param userPoolClientId The ID of the app client that sends the requests.
 */
@ExperimentalAmplifyApi
class CognitoUserContextData internal constructor(
    context: Context,
    val userPoolId: String,
    val userPoolClientId: String,
    private val dispatcher: CoroutineDispatcher,
    private val clock: () -> Long
) {
    constructor(context: Context, userPoolId: String, userPoolClientId: String) : this(
        context = context,
        userPoolId = userPoolId,
        userPoolClientId = userPoolClientId,
        dispatcher = Dispatchers.IO,
        clock = System::currentTimeMillis
    )

    private val context = context.applicationContext
    private val provider = UserContextDataProvider(this.context, userPoolId, userPoolClientId, clock)

    /**
     * Returns the encoded user context data for one request to the user pool.
     *
     * Pass it as the `encodedData` of the request's `UserContextDataType`, for example in an `InitiateAuth` sent with
     * the AWS SDK for Kotlin, or send it to your backend for the `ContextDataType` of an `Admin*` request:
     *
     * ```kotlin
     * val contextData = CognitoUserContextData(context, userPoolId, clientId)
     *
     * val encoded = contextData.encodedData(username, deviceId)
     * val response = cognito.initiateAuth {
     *     authFlow = AuthFlowType.UserPasswordAuth
     *     this.clientId = clientId
     *     authParameters = mapOf("USERNAME" to username, "PASSWORD" to password)
     *     userContextData = UserContextDataType { encodedData = encoded }
     * }
     * ```
     *
     * The data describes this device and app as Amplify's own requests do (device model, manufacturer and build,
     * Android version, screen size, language, time zone, and the app's name, version and target SDK), names the user,
     * holds the time it was made and is signed with the app client ID, so make it for each request. It carries the
     * username and device identifiers: don't log it.
     *
     * @param username The username the request sends. `null` sends `"unknown"`.
     * @param deviceId An ID that stays the same for this device, such as a UUID your app keeps for the user pool.
     * `null` or an empty ID sends the ID this class keeps for the app: on first use it copies the one the AWS SDK for
     * Android's `UserContextDataProvider` kept, so the device keeps its ID when you move off that SDK, or else makes
     * one. `AWSCognitoAuthPlugin` keeps its own ID, which may differ from this one.
     * @return The encoded data, or `null` if [userPoolId] or [userPoolClientId] is blank or the data couldn't be made.
     */
    suspend fun encodedData(username: String?, deviceId: String? = null): String? {
        if (userPoolId.isBlank() || userPoolClientId.isBlank()) return null
        return withContext(dispatcher) {
            val id = deviceId?.ifEmpty { null } ?: StoredDeviceId.get(context, clock)
            provider.getEncodedContextData(username ?: UNKNOWN_USERNAME, id)
        }
    }

    /**
     * Returns an interceptor that adds user context data to the requests a `CognitoIdentityProviderClient` sends. Add
     * it once, when you make the client:
     *
     * ```kotlin
     * val contextData = CognitoUserContextData(context, userPoolId, clientId)
     *
     * val cognito = CognitoIdentityProviderClient {
     *     region = "us-east-1"
     *     interceptors += contextData.interceptor()
     * }
     * ```
     *
     * It sets `userContextData` on the seven requests that have it (`InitiateAuth`, `RespondToAuthChallenge`,
     * `SignUp`, `ConfirmSignUp`, `ForgotPassword`, `ConfirmForgotPassword` and `ResendConfirmationCode`) when their
     * `clientId` is [userPoolClientId], and leaves every other request alone. Each call gets data made for it by
     * [encodedData], for the user the request names: `USERNAME` in `authParameters` or `challengeResponses`, else
     * `username`. A refresh-token sign-in names none, so its data names `"unknown"`.
     *
     * A request whose `userContextData` already has a non-empty `encodedData` is sent as it is; otherwise an
     * `ipAddress` it carries is kept. A retried call resends the same data. The data carries the username and device
     * identifiers, so don't log request bodies.
     *
     * A hosted UI sign-in URL your app builds itself and your backend's `Admin*` requests still need [encodedData].
     *
     * @param deviceId Returns an ID that stays the same for this device, such as a UUID your app keeps for the user
     * pool, given the username the request names (`null` if it names none). Without it, or when it returns `null` or
     * an empty ID, the ID [encodedData] keeps is sent.
     */
    @JvmOverloads
    fun interceptor(deviceId: (suspend (username: String?) -> String?)? = null): HttpInterceptor =
        UserContextDataInterceptor(this, deviceId)
}

private const val UNKNOWN_USERNAME = "unknown"
