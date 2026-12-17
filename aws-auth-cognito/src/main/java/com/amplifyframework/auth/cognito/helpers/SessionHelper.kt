/*
 * Copyright 2022 Amazon.com, Inc. or its affiliates. All Rights Reserved.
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

package com.amplifyframework.auth.cognito.helpers

import com.amplifyframework.statemachine.codegen.data.AWSCredentials
import com.amplifyframework.statemachine.codegen.data.CognitoUserPoolTokens
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal object SessionHelper {
    /**
     * Credentials expiring within this window are treated as already expired, so a request made with them
     * doesn't fail because they expired in transit. Matches amplify-swift's `expiryBufferInSeconds`.
     */
    private val EXPIRY_BUFFER = 2.minutes

    /**
     * Returns true if the access and id tokens do not expire within [EXPIRY_BUFFER] of [now].
     * @return boolean to indicate if the access and id tokens are valid.
     */
    fun isValidTokens(userPoolTokens: CognitoUserPoolTokens, now: Instant = Clock.System.now()): Boolean {
        val idTokenExpiration = userPoolTokens.idToken?.expiration ?: return false
        val accessTokenExpiration = userPoolTokens.accessToken?.expiration ?: return false
        val threshold = now + EXPIRY_BUFFER
        return threshold < idTokenExpiration && threshold < accessTokenExpiration
    }

    /**
     * Returns true if the AWS credentials do not expire within [EXPIRY_BUFFER] of [now].
     * @return boolean to indicate if the AWS credentials are valid.
     */
    fun isValidSession(awsCredentials: AWSCredentials, now: Instant = Clock.System.now()): Boolean {
        val expiration = awsCredentials.expiration?.let { Instant.fromEpochSeconds(it) } ?: return false

        // The upper bound rejects expirations a year or more away, which are v1 timestamps in
        // milliseconds rather than seconds: https://github.com/aws-amplify/amplify-android/issues/2789
        return now + EXPIRY_BUFFER < expiration && now + 365.days > expiration
    }
}

internal fun CognitoUserPoolTokens.isValid() = SessionHelper.isValidTokens(this)
