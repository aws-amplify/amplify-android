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
package com.amplifyframework.storage.s3.client.internal.registry

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.Test

class ScopeKeyTest {
    @Test
    fun `two spellings of one name give one key, in NFD`() {
        // Given: a bucket and a region spelled with a precomposed letter, and with a letter and a combining accent
        val composed = "caf${Char(0x00E9)}"
        val decomposed = "cafe${Char(0x0301)}"

        // When
        val fromComposed = ScopeKey.of("$composed-bucket", "$composed-region")
        val fromDecomposed = ScopeKey.of("$decomposed-bucket", "$decomposed-region")

        // Then: equal keys, with equal hash codes, holding the NFD text
        fromComposed shouldBe fromDecomposed
        fromComposed.hashCode() shouldBe fromDecomposed.hashCode()
        fromComposed.bucket shouldBe "$decomposed-bucket"
        fromComposed.region shouldBe "$decomposed-region"
    }

    @Test
    fun `another bucket or region gives another key`() {
        // Given
        val key = ScopeKey.of("my-app-bucket", "us-east-1")

        // When / Then: names are compared as given, case included, and NFD keeps compatibility variants apart, as
        // Swift's String comparison does: the U+FB01 ligature isn't "fi"
        key shouldBe ScopeKey.of("my-app-bucket", "us-east-1")
        key shouldNotBe ScopeKey.of("my-photos", "us-east-1")
        key shouldNotBe ScopeKey.of("my-app-bucket", "eu-west-1")
        key shouldNotBe ScopeKey.of("My-App-Bucket", "us-east-1")
        ScopeKey.of("${Char(0xFB01)}le-bucket", "us-east-1") shouldNotBe ScopeKey.of("file-bucket", "us-east-1")
    }
}
