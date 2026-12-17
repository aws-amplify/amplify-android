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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.Base64
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UserContextDataProviderTest {
    private var now = 1_000L
    private val provider = UserContextDataProvider(
        context = ApplicationProvider.getApplicationContext<Context>(),
        poolId = "us-east-1_EXAMPLE",
        clientId = "client-id",
        clock = { now }
    )

    @Test
    fun `stamps each call with the time it was made`() {
        val first = timestampOf(provider.getEncodedContextData("alice", "device-1").shouldNotBeNull())
        now = 2_000L
        val second = timestampOf(provider.getEncodedContextData("alice", "device-1").shouldNotBeNull())

        first shouldBe "1000"
        second shouldBe "2000"
    }

    private fun timestampOf(encoded: String): String {
        val response = JSONObject(String(Base64.getMimeDecoder().decode(encoded)))
        return JSONObject(response.getString("payload")).getString("timestamp")
    }
}
