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
package com.amplifyframework.storage.s3.client.internal.client

import io.kotest.matchers.shouldBe
import org.junit.Test

class NameChecksTest {
    private val everyChar = (Char.MIN_VALUE..Char.MAX_VALUE).toList()

    @Test
    fun `whitespace is exactly the 26 code points of Swift's whitespacesAndNewlines`() {
        // Given: every UTF-16 code unit
        // When
        val whitespace = everyChar.filter { it.toString().hasWhitespace() }

        // Then: Swift's set, which adds U+0085 and U+200B to Char.isWhitespace() and lacks its U+001C to U+001F
        whitespace.map { it.code } shouldBe (0x0009..0x000D) + listOf(0x0020, 0x0085, 0x00A0, 0x1680) +
            (0x2000..0x200B) + listOf(0x2028, 0x2029, 0x202F, 0x205F, 0x3000)
        (whitespace - everyChar.filter { it.isWhitespace() }.toSet()).map { it.code } shouldBe listOf(0x0085, 0x200B)
        (everyChar.filter { it.isWhitespace() } - whitespace.toSet()).map { it.code } shouldBe (0x001C..0x001F).toList()
    }

    @Test
    fun `blank means empty or only whitespace`() {
        // Given / When / Then: the shared vectors
        "".isBlankName() shouldBe true
        " ${Char(0x3000)}".isBlankName() shouldBe true
        "${Char(0x0085)}${Char(0x200B)}".isBlankName() shouldBe true
        Char(0x001C).toString().isBlankName() shouldBe false
        " a ".isBlankName() shouldBe false
    }

    @Test
    fun `control characters are C0, DEL and C1`() {
        // Given / When
        val control = everyChar.filter { it.toString().hasControlCharacter() }

        // Then
        control.map { it.code } shouldBe (0x0000..0x001F) + (0x007F..0x009F)
    }

    @Test
    fun `region characters are lowercase ASCII letters, digits and hyphens`() {
        // Given / When
        val allowed = everyChar.filter { it.toString().hasOnlyRegionCharacters() }

        // Then
        allowed shouldBe listOf('-') + ('0'..'9') + ('a'..'z')
        "".hasOnlyRegionCharacters() shouldBe true
    }
}
