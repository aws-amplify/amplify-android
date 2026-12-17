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
package com.amplifyframework.appsync.testutils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.auth.CognitoCredentialsProvider
import com.amplifyframework.auth.cognito.AWSCognitoAuthPlugin
import com.amplifyframework.auth.cognito.AWSCognitoAuthSession
import com.amplifyframework.core.AmplifyConfiguration
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.credentials.toAwsCredentialsProvider
import com.amplifyframework.kotlin.core.Amplify
import org.json.JSONObject

/**
 * Supplies real Cognito identities, through the V2 Auth category, for the User Pools and IAM tests.
 *
 * Auth is configured from `awsconfiguration`, which has the shape of a Gen1 `awsCognitoAuthPlugin`
 * configuration. Amplify can only be configured once per process, so it is configured here, lazily,
 * and nowhere else; the client itself never touches the Amplify singletons.
 */
internal object TestCognito {

    private var configured = false

    /** Configures Auth if it is not already. Skips the calling test when the config is absent. */
    @Synchronized
    fun configureOrSkip() {
        val pluginConfig = TestBackends.rawJsonOrSkip("awsconfiguration")
        if (configured) return
        val context = ApplicationProvider.getApplicationContext<Context>()
        Amplify.addPlugin(AWSCognitoAuthPlugin())
        Amplify.configure(
            AmplifyConfiguration.fromJson(
                JSONObject().put(
                    "auth",
                    JSONObject().put("plugins", JSONObject().put("awsCognitoAuthPlugin", pluginConfig))
                )
            ),
            context
        )
        configured = true
    }

    /** Signs in as the user in `credentials`, signing out first so no earlier test's session leaks in. */
    suspend fun signIn() {
        configureOrSkip()
        val user = TestBackends.rawJsonOrSkip("credentials")
        Amplify.Auth.signOut()
        Amplify.Auth.signIn(user.getString("username"), user.getString("password"))
    }

    suspend fun signOut() {
        configureOrSkip()
        Amplify.Auth.signOut()
    }

    /** The signed-in user's User Pools access token. */
    suspend fun accessToken(): String {
        val session = Amplify.Auth.fetchAuthSession() as AWSCognitoAuthSession
        return session.userPoolTokensResult.value?.accessToken
            ?: error("No User Pools access token is available. Is a user signed in?")
    }

    /** IAM credentials for the current session, vended by the identity pool. */
    fun credentialsProvider(): AwsCredentialsProvider<AwsCredentials> =
        CognitoCredentialsProvider().toAwsCredentialsProvider()
}
