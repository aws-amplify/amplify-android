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

import com.amplifyframework.core.model.temporal.Temporal
import io.kotest.matchers.shouldBe
import org.junit.Test

/**
 * Tests the client's Gson instance: the adapter registrations and the null handling that requests and
 * responses depend on.
 */
class AppSyncGsonTest {

    private val gson = AppSyncGson(RecordingModelLoader()).gson

    @Test
    fun `nulls are serialized rather than omitted`() {
        val json = gson.toJson(mapOf("name" to null, "id" to "1"))

        // A mutation that clears a field needs the explicit null: an absent field means "leave
        // unchanged" to AppSync, which is a different request.
        json shouldBe """{"name":null,"id":"1"}"""
    }

    @Test
    fun `temporal adapters are registered`() {
        val date = Temporal.Date("2026-01-02")

        gson.toJson(date) shouldBe """"2026-01-02""""
    }
}
