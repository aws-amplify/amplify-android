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
package com.amplifyframework.storage.s3.client.internal.work

import android.content.Context
import androidx.work.Data
import androidx.work.WorkerParameters
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData.Decoded
import com.amplifyframework.storage.s3.client.support.photos
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.lang.reflect.Modifier
import org.junit.Test

/**
 * The hold work's frozen names (G7, D44), golden-tested with `my-photos` in `us-east-1`: saved work names them, so a
 * change here strands it. Also what its `Data` may hold (D25): the bucket and region, never a key, path or ID.
 */
class HoldWorkDataTest {
    private val tags = setOf(
        "com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker",
        "amplify-s3",
        "amplify-s3-7854079d79d63ca3"
    )

    @Test
    fun `the worker's class name, the unique name, the tags and the data keys never change`() {
        // Given: the golden scope
        val hash16 = photos.hash16

        // Then: each name is the frozen one
        TransferHoldWorker::class.java.name shouldBe
            "com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker"
        HoldWorkData.uniqueName(hash16) shouldBe "amplify-s3-hold-7854079d79d63ca3"
        HoldWorkData.TAG shouldBe "amplify-s3"
        HoldWorkData.scopeTag(hash16) shouldBe "amplify-s3-7854079d79d63ca3"
        HoldWorkData.VERSION_KEY shouldBe "amplify.s3.v"
        HoldWorkData.BUCKET_KEY shouldBe "amplify.s3.bucket"
        HoldWorkData.REGION_KEY shouldBe "amplify.s3.region"
        HoldWorkData.VERSION shouldBe 1
    }

    @Test
    fun `the data holds the format, the bucket and the region, and nothing else`() {
        // When
        val data = HoldWorkData.encode(photos)

        // Then: three values, about 100 bytes of WorkManager's 10 KB, with no key, path or transfer ID
        data.keyValueMap shouldBe mapOf(
            "amplify.s3.v" to 1,
            "amplify.s3.bucket" to "my-photos",
            "amplify.s3.region" to "us-east-1"
        )
    }

    @Test
    fun `what encode makes decodes to its scope, whatever the bucket's spelling`() {
        // Given: one bucket name spelled composed and decomposed
        val composed = ScopeKey.of("caf\u00E9-uploads", "us-east-1")
        val decomposed = ScopeKey.of("cafe\u0301-uploads", "us-east-1")

        // When
        val decoded = HoldWorkData.decode(
            HoldWorkData.encode(composed),
            setOf(HoldWorkData.scopeTag(decomposed.hash16))
        )

        // Then: the scope both spellings share
        decoded shouldBe Decoded.Scope(decomposed)
        HoldWorkData.decode(HoldWorkData.encode(photos), tags) shouldBe Decoded.Scope(photos)
    }

    @Test
    fun `data of another format, with no bucket or region, or whose tags name another scope is refused`() {
        // Given: what a newer or foreign version could have saved
        val golden = HoldWorkData.encode(photos)
        val refused = mapOf(
            "a newer format" to (Data.Builder().putAll(golden).putInt("amplify.s3.v", 2).build() to tags),
            "no format" to (Data.Builder().putString("amplify.s3.bucket", "my-photos").build() to tags),
            "a format as text" to (Data.Builder().putAll(golden).putString("amplify.s3.v", "1").build() to tags),
            "no bucket" to (Data.Builder().putAll(golden).putString("amplify.s3.bucket", null).build() to tags),
            "a blank region" to (Data.Builder().putAll(golden).putString("amplify.s3.region", " ").build() to tags),
            "another scope's tag" to (golden to setOf("amplify-s3", "amplify-s3-0000000000000000")),
            "no scope tag" to (golden to setOf("amplify-s3"))
        )

        // Then: each is refused, with a reason that names no bucket or region
        refused.forEach { (name, case) ->
            val (data, workTags) = case
            val decoded = HoldWorkData.decode(data, workTags)
            decoded.shouldBeInstanceOf<Decoded.Refused>()
            (name to ("my-photos" in decoded.reason || "us-east-1" in decoded.reason)) shouldBe (name to false)
        }
    }

    @Test
    fun `the worker has the public constructor WorkManager's default factory builds it with`() {
        // When
        val constructor = TransferHoldWorker::class.java.getDeclaredConstructor(
            Context::class.java,
            WorkerParameters::class.java
        )

        // Then: a public, top-level class with a public (Context, WorkerParameters) constructor
        Modifier.isPublic(constructor.modifiers) shouldBe true
        Modifier.isPublic(TransferHoldWorker::class.java.modifiers) shouldBe true
        TransferHoldWorker::class.java.enclosingClass shouldBe null
    }

    @Test
    fun `the shared consumer rules keep the worker, so R8 never renames or removes it`() {
        // Given: the rules every library module ships (AndroidLibraryConventionPlugin)
        val rules = File(System.getProperty("user.dir"), "../configuration/consumer-rules.pro").readText()

        // Then: they keep every class under com.amplifyframework, the worker's package among them
        rules shouldContain "-keep class com.amplifyframework.** { *; }"
        TransferHoldWorker::class.java.name.startsWith("com.amplifyframework.") shouldBe true
    }
}
