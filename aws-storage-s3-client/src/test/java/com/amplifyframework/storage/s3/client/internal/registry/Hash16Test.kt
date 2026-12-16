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

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.Test

/** The scope hash that names a store; Swift's TransferScopeNamesTests, with design-android.md §4's goldens. */
class Hash16Test {
    @Test
    fun `the hash is the start of the SHA-256 of the bucket and region`() {
        // Given / When / Then: each is the first 16 lowercase hex of `printf 'bucket|region' | shasum -a 256`
        ScopeKey.of("my-photos", "us-east-1").hash16.value shouldBe "7854079d79d63ca3"
        ScopeKey.of("my-app-bucket", "us-east-1").hash16.value shouldBe "2fb793783d5b04bc"
        ScopeKey.of("my-photos", "us-west-2").hash16.value shouldBe "575c730c89c53df0"
        ScopeKey.of("cafe-uploads", "region-1").hash16.value shouldBe "897cfb57109fa44b"
    }

    @Test
    fun `composed and decomposed spellings have one hash, the decomposed form's`() {
        // Given: café-uploads|région-1 spelled with a composed é (NFC) and with e and a combining accent (NFD)
        val composed = ScopeKey.of("caf\u00E9-uploads", "r\u00E9gion-1")
        val decomposed = ScopeKey.of("cafe\u0301-uploads", "re\u0301gion-1")

        // When / Then: one hash, that of `printf 'cafe\xcc\x81-uploads|re\xcc\x81gion-1'`; the composed bytes would
        // give 325c6a5a1aad4517, and the unaccented names another hash
        composed.hash16.value shouldBe "6bd624370850ce7d"
        decomposed.hash16 shouldBe composed.hash16
        composed.hash16.value shouldNotBe "325c6a5a1aad4517"
        ScopeKey.of("cafe-uploads", "region-1").hash16 shouldNotBe composed.hash16
    }

    @Test
    fun `the store, lock file and staging directory are named after the hash`() {
        // Given
        val hash = ScopeKey.of("my-photos", "us-east-1").hash16

        // When / Then: design-android.md §4's names; the design's example store name is no hash of this scope
        hash.storeFileName shouldBe "awss3transfer_7854079d79d63ca3.db"
        hash.lockFileName shouldBe "awss3transfer_7854079d79d63ca3.db.lock"
        hash.stagingDirectoryName shouldBe "7854079d79d63ca3"
        hash.toString() shouldBe "7854079d79d63ca3"
        hash.storeFileName shouldNotBe "awss3transfer_3f7a9c1e5b2d8046.db"
    }

    @Test
    fun `only 16 lowercase hex characters parse as a hash`() {
        // Given: a scope's hash, and texts that would make a store name no plain file name, or another file's: too
        // short or long, upper case, not hex, a path, a NUL, and 16 digits of other scripts (fullwidth, Arabic-Indic)
        val hash = ScopeKey.of("my-photos", "us-east-1").hash16
        val refused = listOf(
            "",
            "7854079d79d63ca",
            "7854079d79d63ca3a",
            "7854079D79D63CA3",
            "7854079d79d63cag",
            "../../../etc/pas",
            "7854079d79d63ca/",
            "7854079d79d6\u00003ca",
            hash.value.map { (it.code + 0xFEE0).toChar() }.joinToString(""),
            "\u0667854079d79d63ca3"
        )

        // When / Then: the hash's own text parses back to it, and nothing else parses
        Hash16.parse(hash.value) shouldBe hash
        Hash16.parse("0123456789abcdef")?.value shouldBe "0123456789abcdef"
        refused.forEach { Hash16.parse(it).shouldBeNull() }
    }
}
