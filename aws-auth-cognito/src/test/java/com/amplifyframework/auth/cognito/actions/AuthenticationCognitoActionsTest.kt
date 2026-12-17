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

package com.amplifyframework.auth.cognito.actions

import com.amplifyframework.auth.cognito.AuthEnvironment
import com.amplifyframework.auth.cognito.StoreClientBehavior
import com.amplifyframework.auth.cognito.mockSignedInData
import com.amplifyframework.logging.Logger
import com.amplifyframework.statemachine.EventDispatcher
import com.amplifyframework.statemachine.codegen.data.AmplifyCredential
import com.amplifyframework.statemachine.codegen.data.CognitoUserPoolTokens
import com.amplifyframework.statemachine.codegen.data.CredentialType
import com.amplifyframework.statemachine.codegen.data.SignOutData
import com.amplifyframework.statemachine.codegen.events.AuthenticationEvent
import com.amplifyframework.statemachine.codegen.events.SignOutEvent
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AuthenticationCognitoActionsTest {

    private val staleSignedInData = mockSignedInData(
        cognitoUserPoolTokens = CognitoUserPoolTokens(
            idToken = "stale_id",
            accessToken = "stale_access",
            refreshToken = "stale_refresh",
            expiration = 0
        )
    )
    private val refreshedSignedInData = staleSignedInData.copy(
        cognitoUserPoolTokens = CognitoUserPoolTokens(
            idToken = "refreshed_id",
            accessToken = "refreshed_access",
            refreshToken = "refreshed_refresh",
            expiration = 3600
        )
    )

    private val credentialStoreClient = mockk<StoreClientBehavior>()
    private val logger = mockk<Logger>(relaxed = true)
    private val dispatcher = mockk<EventDispatcher>(relaxed = true)

    private val authEnvironment = AuthEnvironment(
        context = mockk(),
        configuration = mockk(),
        cognitoAuthService = mockk(),
        credentialStoreClient = credentialStoreClient,
        hostedUIClient = null,
        logger = logger
    )

    private fun signOutRequested(globalSignOut: Boolean) =
        AuthenticationEvent.EventType.SignOutRequested(SignOutData(globalSignOut = globalSignOut))

    @Test
    fun `global sign out uses refreshed tokens from the credential store`() = runTest {
        coEvery {
            credentialStoreClient.loadCredentials(CredentialType.Amplify)
        } returns AmplifyCredential.UserPool(refreshedSignedInData)

        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = true), staleSignedInData)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    val type = (it as SignOutEvent).eventType
                    type.shouldBeInstanceOf<SignOutEvent.EventType.SignOutGlobally>()
                    type.signedInData shouldBe refreshedSignedInData
                }
            )
        }
    }

    @Test
    fun `revoke token uses refreshed tokens from a user and identity pool credential`() = runTest {
        coEvery {
            credentialStoreClient.loadCredentials(CredentialType.Amplify)
        } returns AmplifyCredential.UserAndIdentityPool(refreshedSignedInData, "identity_id", mockk())

        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = false), staleSignedInData)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    val type = (it as SignOutEvent).eventType
                    type.shouldBeInstanceOf<SignOutEvent.EventType.RevokeToken>()
                    type.signedInData shouldBe refreshedSignedInData
                }
            )
        }
    }

    @Test
    fun `sign out falls back to state tokens when the stored credential is for another user`() = runTest {
        coEvery {
            credentialStoreClient.loadCredentials(CredentialType.Amplify)
        } returns AmplifyCredential.UserPool(refreshedSignedInData.copy(userId = "other_user"))

        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = true), staleSignedInData)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    val type = (it as SignOutEvent).eventType
                    type.shouldBeInstanceOf<SignOutEvent.EventType.SignOutGlobally>()
                    type.signedInData shouldBe staleSignedInData
                }
            )
        }
    }

    @Test
    fun `sign out falls back to state tokens when the credential store has no user pool credential`() = runTest {
        coEvery { credentialStoreClient.loadCredentials(CredentialType.Amplify) } returns AmplifyCredential.Empty

        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = true), staleSignedInData)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    val type = (it as SignOutEvent).eventType
                    type.shouldBeInstanceOf<SignOutEvent.EventType.SignOutGlobally>()
                    type.signedInData shouldBe staleSignedInData
                }
            )
        }
    }

    @Test
    fun `sign out falls back to state tokens when loading credentials fails`() = runTest {
        coEvery { credentialStoreClient.loadCredentials(CredentialType.Amplify) } throws Exception("load failed")

        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = false), staleSignedInData)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    val type = (it as SignOutEvent).eventType
                    type.shouldBeInstanceOf<SignOutEvent.EventType.RevokeToken>()
                    type.signedInData shouldBe staleSignedInData
                }
            )
        }
    }

    @Test
    fun `sign out without signed in data signs out locally without loading credentials`() = runTest {
        AuthenticationCognitoActions.initiateSignOutAction(signOutRequested(globalSignOut = true), null)
            .execute(dispatcher, authEnvironment)

        verify {
            dispatcher.send(
                withArg {
                    (it as SignOutEvent).eventType.shouldBeInstanceOf<SignOutEvent.EventType.SignOutLocally>()
                }
            )
        }
        coVerify(exactly = 0) { credentialStoreClient.loadCredentials(any()) }
    }
}
