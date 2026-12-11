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

import aws.sdk.kotlin.services.cognitoidentityprovider.model.ConfirmForgotPasswordRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ConfirmSignUpRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ForgotPasswordRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.InitiateAuthRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.ResendConfirmationCodeRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.RespondToAuthChallengeRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.SignUpRequest
import aws.sdk.kotlin.services.cognitoidentityprovider.model.UserContextDataType
import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import com.amplifyframework.annotations.ExperimentalAmplifyApi

/**
 * The interceptor [CognitoUserContextData.interceptor] returns. It runs before serialization, which happens once per
 * call, so retries resend the same data.
 */
@OptIn(ExperimentalAmplifyApi::class)
internal class UserContextDataInterceptor(
    private val contextData: CognitoUserContextData,
    private val deviceId: (suspend (username: String?) -> String?)?
) : HttpInterceptor {

    override suspend fun modifyBeforeSerialization(context: RequestInterceptorContext<Any>): Any {
        val request = context.request
        val target = request.toTarget() ?: return request
        if (target.clientId != contextData.userPoolClientId) return request
        if (!target.userContextData?.encodedData.isNullOrEmpty()) return request

        val encodedData = contextData.encodedData(target.username, deviceId?.invoke(target.username))
            ?: return request
        val userContextData = target.userContextData?.copy { this.encodedData = encodedData }
            ?: UserContextDataType { this.encodedData = encodedData }
        return target.withUserContextData(userContextData)
    }

    /** The fields of one of the seven requests that carry `UserContextDataType`. */
    private class Target(
        val clientId: String?,
        val username: String?,
        val userContextData: UserContextDataType?,
        val withUserContextData: (UserContextDataType) -> Any
    )

    private fun Any.toTarget(): Target? = when (this) {
        is InitiateAuthRequest -> Target(clientId, authParameters?.get(USERNAME), userContextData) {
            copy { userContextData = it }
        }
        is RespondToAuthChallengeRequest -> Target(clientId, challengeResponses?.get(USERNAME), userContextData) {
            copy { userContextData = it }
        }
        is SignUpRequest -> Target(clientId, username, userContextData) { copy { userContextData = it } }
        is ConfirmSignUpRequest -> Target(clientId, username, userContextData) { copy { userContextData = it } }
        is ForgotPasswordRequest -> Target(clientId, username, userContextData) { copy { userContextData = it } }
        is ConfirmForgotPasswordRequest -> Target(clientId, username, userContextData) {
            copy { userContextData = it }
        }
        is ResendConfirmationCodeRequest -> Target(clientId, username, userContextData) {
            copy { userContextData = it }
        }
        else -> null
    }

    private companion object {
        const val USERNAME = "USERNAME"
    }
}
