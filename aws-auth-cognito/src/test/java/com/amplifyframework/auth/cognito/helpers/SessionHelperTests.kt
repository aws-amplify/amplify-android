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
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import kotlin.test.assertFalse
import org.junit.Test

class SessionHelperTests {

    private val dummyToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJ1c2VybmFtZSI6IkpvaG4gRG9lIiwiZXhwIjoxNTE2Mj" +
        "M5MDIyfQ.e4RpZTfAb3oXkfq3IwHtR_8Zhn0U1JDV7McZPlBXyhw"

    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private val dummyUserPoolTokens = CognitoUserPoolTokens(
        idToken = dummyToken,
        accessToken = dummyToken,
        refreshToken = "",
        expiration = 0
    )

    @Test
    fun testIsInvalid() {
        assertFalse(SessionHelper.isValidTokens(dummyUserPoolTokens))
    }

    @Test
    fun testIsInvalidNullTokens() {
        assertFalse(SessionHelper.isValidTokens(CognitoUserPoolTokens(null as String?, null, null, 0)))
    }

    @Test
    fun testsIsInvalidSession() {
        assertFalse(SessionHelper.isValidSession(AWSCredentials.empty))
    }

    @Test
    fun `Pulling a V1 credential should fail isValidSession check`() {
        // Expiration is encoded in ms to simulate v1 > v2 migration issue
        assertFalse(
            SessionHelper.isValidSession(
                AWSCredentials(
                    accessKeyId = dummyToken,
                    secretAccessKey = dummyToken,
                    sessionToken = dummyToken,
                    expiration = Instant.now().plus(30, ChronoUnit.MINUTES).toEpochMilli()
                )
            )
        )
    }

    @Test
    fun `Session with an expiration in the past should fail isValidSession check`() {
        assertFalse(
            SessionHelper.isValidSession(
                AWSCredentials(
                    accessKeyId = dummyToken,
                    secretAccessKey = dummyToken,
                    sessionToken = dummyToken,
                    expiration = Instant.now().minus(1, ChronoUnit.MINUTES).epochSecond
                )
            )
        )
    }

    @Test
    fun `Session expiring after the expiry buffer should pass isValidSession check`() {
        SessionHelper.isValidSession(credentialsExpiringAt(now.plusSeconds(180)), now) shouldBe true
    }

    @Test
    fun `Session expiring within the expiry buffer should fail isValidSession check`() {
        SessionHelper.isValidSession(credentialsExpiringAt(now.plusSeconds(60)), now) shouldBe false
    }

    @Test
    fun `Session expiring exactly at the end of the expiry buffer should fail isValidSession check`() {
        SessionHelper.isValidSession(credentialsExpiringAt(now.plusSeconds(120)), now) shouldBe false
    }

    @Test
    fun `Tokens expiring after the expiry buffer should pass isValidTokens check`() {
        val tokens = tokensExpiringAt(idToken = now.plusSeconds(180), accessToken = now.plusSeconds(180))

        SessionHelper.isValidTokens(tokens, now) shouldBe true
    }

    @Test
    fun `Tokens should fail isValidTokens check when the id token expires within the expiry buffer`() {
        val tokens = tokensExpiringAt(idToken = now.plusSeconds(60), accessToken = now.plusSeconds(180))

        SessionHelper.isValidTokens(tokens, now) shouldBe false
    }

    @Test
    fun `Tokens should fail isValidTokens check when the access token expires within the expiry buffer`() {
        val tokens = tokensExpiringAt(idToken = now.plusSeconds(180), accessToken = now.plusSeconds(60))

        SessionHelper.isValidTokens(tokens, now) shouldBe false
    }

    @Test
    fun `Tokens without an expiration claim should fail isValidTokens check`() {
        val tokenWithoutExp = jwtWithPayload("{}")
        val tokens = CognitoUserPoolTokens(tokenWithoutExp, tokenWithoutExp, null, 0)

        SessionHelper.isValidTokens(tokens, now) shouldBe false
    }

    private fun credentialsExpiringAt(expiration: Instant) = AWSCredentials(
        accessKeyId = dummyToken,
        secretAccessKey = dummyToken,
        sessionToken = dummyToken,
        expiration = expiration.epochSecond
    )

    private fun tokensExpiringAt(idToken: Instant, accessToken: Instant) = CognitoUserPoolTokens(
        idToken = jwtWithPayload("""{"exp":${idToken.epochSecond}}"""),
        accessToken = jwtWithPayload("""{"exp":${accessToken.epochSecond}}"""),
        refreshToken = null,
        expiration = 0
    )

    private fun jwtWithPayload(json: String): String {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        return "header.$payload.signature"
    }
}
