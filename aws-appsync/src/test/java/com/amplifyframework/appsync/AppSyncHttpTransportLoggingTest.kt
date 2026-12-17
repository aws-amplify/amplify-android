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
package com.amplifyframework.appsync

import com.amplifyframework.api.aws.AppSyncGraphQLRequest
import com.amplifyframework.core.model.AuthRule
import com.amplifyframework.core.model.AuthStrategy
import com.amplifyframework.core.model.ModelOperation
import com.amplifyframework.core.model.ModelSchema
import com.amplifyframework.foundation.logging.LogLevel
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests what [AppSyncHttpTransport] logs: the outcomes a caller is not told about, and nothing that
 * would leak a credential.
 *
 * Robolectric is required because the transport sets a User-Agent, and building it reads
 * `android.os.Build`, which is a stub on a plain JVM.
 */
@RunWith(RobolectricTestRunner::class)
class AppSyncHttpTransportLoggingTest {

    private val server = MockWebServer().apply { start() }
    private val logger = RecordingLogger()

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `a request that succeeds first time logs nothing`() = runTest {
        server.enqueue(jsonResponse("""{"data":"hello"}"""))

        transport().execute(modelRequest())

        logger.entries.shouldBeEmpty()
    }

    @Test
    fun `falling back after a rejected identity is logged with both modes`() = runTest {
        server.enqueue(jsonResponse("""{"errors":[{"message":"no","extensions":{"errorType":"Unauthorized"}}]}"""))
        server.enqueue(jsonResponse("""{"data":"hello"}"""))

        transport().execute(modelRequest())

        val entry = logger.entries.single()
        entry.level shouldBe LogLevel.Debug
        entry.message shouldContain "USER_POOLS"
        entry.message shouldContain "API_KEY"
        entry.cause.shouldBeInstanceOf<AppSyncGraphQLErrorException>()
    }

    @Test
    fun `falling back after credentials could not be obtained logs the reason`() = runTest {
        server.enqueue(jsonResponse("""{"data":"hello"}"""))

        transport(userPools = AppSyncClientAuthorizer.UserPools { error("signed out") }).execute(modelRequest())

        logger.entries.single().cause.shouldBeInstanceOf<AppSyncTokenFetchException>()
    }

    @Test
    fun `fallback logs carry no credentials`() = runTest {
        server.enqueue(MockResponse.Builder().code(401).body("""{"errors":[]}""").build())
        server.enqueue(jsonResponse("""{"data":"hello"}"""))

        transport().execute(modelRequest())

        logger.entries shouldHaveSize 1
        logger.entries.forEach {
            it.message shouldNotContain TOKEN
            it.message shouldNotContain API_KEY
        }
    }

    @Test
    fun `an error body that cannot be read is logged rather than dropped`() = runTest {
        server.enqueue(MockResponse.Builder().code(400).body("not json").build())

        shouldThrow<AppSyncValidationException> { transport().execute(modelRequest()) }

        val entry = logger.entries.single()
        entry.message shouldContain "400"
        entry.cause.shouldNotBeNull()
    }

    private fun transport(
        userPools: AppSyncClientAuthorizer = AppSyncClientAuthorizer.UserPools { TOKEN }
    ): AppSyncHttpTransport {
        val authorization = AppSyncAuthorization.Multi(
            defaultAuthMode = AppSyncAuthMode.API_KEY,
            authorizers = listOf(AppSyncClientAuthorizer.ApiKey(API_KEY), userPools)
        )
        return AppSyncHttpTransport(
            endpoint = server.url("/graphql").toString(),
            client = OkHttpClient(),
            authorization = authorization,
            decorator = AppSyncRequestDecorator("us-east-1"),
            deserializer = AppSyncResponseDeserializer(AppSyncGson(RecordingModelLoader()).gson),
            logger = logger
        )
    }

    private fun jsonResponse(body: String) = MockResponse.Builder()
        .setHeader("content-type", "application/json")
        .body(body)
        .build()

    /** Owner then public rules, so User Pools is tried first and the API key second. */
    private fun modelRequest(): AppSyncGraphQLRequest<String> {
        val ownerRule = AuthRule.builder()
            .authStrategy(AuthStrategy.OWNER)
            .authProvider(AuthStrategy.OWNER.defaultAuthProvider)
            .identityClaim("cognito:username")
            .ownerField("owner")
            .operations(listOf(ModelOperation.READ))
            .build()
        val publicRule = AuthRule.builder()
            .authStrategy(AuthStrategy.PUBLIC)
            .authProvider(AuthStrategy.Provider.API_KEY)
            .operations(listOf(ModelOperation.READ))
            .build()
        return mockk {
            every { content } returns """{"query":"query { getTodo(id: \"1\") { id } }"}"""
            every { responseType } returns String::class.java
            every { modelSchema } returns ModelSchema.builder()
                .name("Todo")
                .authRules(listOf(ownerRule, publicRule))
                .build()
            every { authRuleOperation } returns ModelOperation.READ
            every { authorizationType } returns null
        }
    }

    private companion object {
        const val TOKEN = "user-pools-token-secret"
        const val API_KEY = "da2-fakekey-secret"
    }
}
