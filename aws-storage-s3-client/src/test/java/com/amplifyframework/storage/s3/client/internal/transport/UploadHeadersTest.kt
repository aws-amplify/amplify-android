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
package com.amplifyframework.storage.s3.client.internal.transport

import aws.smithy.kotlin.runtime.text.encoding.decodeBase64
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.Test

/** D17's header rules: RFC 2047 values, HTTP-token names, printable-ASCII content types, and texts with no value. */
class UploadHeadersTest {
    private val nameSuggestion = "Use metadata names of ASCII letters, digits and hyphens, such as \"camera-model\"."

    @Test
    fun `a value a header keeps goes as it is, and any other as one encoded word of its UTF-8`() {
        // Given: printable ASCII from a space to a tilde, an empty value, and text that isn't an encoded word; then
        // values outside it: Latin-1, a CR and an LF, a tab, DEL, a control character and a character outside the
        // BMP; values a header would trim, with a space at either end; and values holding an encoded word, which S3
        // would decode
        val asIs = listOf(
            "Canon EOS R5",
            "",
            "a !\"#\$%&'()*+,-./0123456789:;<=>?@AZ[\\]^_`az{|}~",
            "=?",
            "a=?b?c",
            "=?UTF-8?X?SGk=?="
        )
        val encoded = listOf(
            "café",
            "line\r\nbreak",
            "tab\there",
            "del\u007F",
            "nul\u0000",
            "camera 📷",
            " Draft",
            "Draft ",
            " ",
            "=?UTF-8?B?SGk=?=",
            "note: =?iso-8859-1?q?caf=E9?= here"
        )

        // When / Then: the first as given; each other as =?UTF-8?B?…?= whose base64 decodes to its UTF-8
        asIs.forEach { withClue(it) { UploadHeaders.headerValue(it) shouldBe it } }
        encoded.forEach { value ->
            withClue(value) {
                val word = UploadHeaders.headerValue(value)
                word.startsWith("=?UTF-8?B?") shouldBe true
                word.endsWith("?=") shouldBe true
                val base64 = word.removePrefix("=?UTF-8?B?").removeSuffix("?=")
                base64.decodeBase64() shouldBe value
                word.all { it.code in 0x20..0x7e } shouldBe true
            }
        }
        UploadHeaders.headerValue("café") shouldBe "=?UTF-8?B?Y2Fmw6k=?="
        UploadHeaders.encoded(mapOf("a" to "x", "b" to "é")) shouldBe mapOf("a" to "x", "b" to "=?UTF-8?B?w6k=?=")
    }

    @Test
    fun `metadata names must be HTTP tokens, and the content type printable ASCII`() {
        // Given: names of letters, digits and each of the token's 15 symbols, and a content type with a parameter
        val tokens = mapOf("camera-model" to "x", "A1" to "x", "!#\$%&'*+-.^_`|~" to "x")

        // When / Then: they can be sent, with or without a content type
        UploadHeaders.failure(tokens, "text/plain; charset=utf-8").shouldBeNull()
        UploadHeaders.failure(emptyMap(), null).shouldBeNull()
        UploadHeaders.contentType(null) shouldBe "application/octet-stream"
        UploadHeaders.contentType("image/jpeg") shouldBe "image/jpeg"
    }

    @Test
    fun `a name a header can't hold, or a content type outside printable ASCII, is validation naming the code point`() {
        // Given: the names OkHttp passes and that corrupt a request (a colon, a semicolon, a slash), and ones it
        // refuses after signing (a space, a control character, non-ASCII, a character outside the BMP), an empty
        // name, and content types with Latin-1, a CR and a tab
        val names = listOf(
            "a:b" to "U+003A",
            "a;b" to "U+003B",
            "a/b" to "U+002F",
            "a b" to "U+0020",
            "a\u0001b" to "U+0001",
            "naïve" to "U+00EF",
            "photo📷" to "U+1F4F7"
        )
        val contentTypes = listOf("image/jpég" to "U+00E9", "text/plain\r\n" to "U+000D", "text/\tplain" to "U+0009")

        // When / Then: each fails with its first such code point, and no text holds the name or the content type
        names.forEach { (name, codePoint) ->
            withClue(name) {
                val error = UploadHeaders.failure(mapOf(name to "value"), null).shouldNotBeNull()
                error.message shouldBe "A metadata name has the character $codePoint, which a header name can't " +
                    "hold, and metadata is sent as headers."
                error.recoverySuggestion shouldBe nameSuggestion
                listOf(error.message, error.recoverySuggestion, error.toString()).forEach {
                    it.orEmpty() shouldNotContain name
                }
            }
        }
        UploadHeaders.failure(mapOf("" to "value"), null).shouldNotBeNull().message shouldBe
            "A metadata name is empty, and metadata is sent as headers, whose names can't be empty."
        contentTypes.forEach { (contentType, codePoint) ->
            withClue(contentType) {
                val error = UploadHeaders.failure(emptyMap(), contentType).shouldNotBeNull()
                error.message shouldBe "The content type has the character $codePoint, which can't be sent: the " +
                    "content type is sent as a header, which carries printable ASCII only."
                error.recoverySuggestion shouldBe "Pass a media type of ASCII characters, such as \"image/jpeg\"."
                error.message.orEmpty() shouldNotContain contentType
            }
        }
    }

    @Test
    fun `names that differ only in case are validation, since header names ignore case`() {
        // Given: two names a header would send as one, among others, inserted in either order
        val first = linkedMapOf("Author" to "Ana", "camera" to "X100", "author" to "Bo")
        val second = linkedMapOf("author" to "Bo", "camera" to "X100", "Author" to "Ana")

        // When
        val errors = listOf(first, second).map { UploadHeaders.failure(it, null).shouldNotBeNull() }

        // Then: the same error either way, whose texts name neither name
        errors.map { it.message }.distinct() shouldBe listOf(
            "Two metadata names differ only in case, and metadata is sent as headers, whose names ignore case."
        )
        errors[0].recoverySuggestion shouldBe "Use metadata names that differ in more than letter case."
        listOf(errors[0].message, errors[0].recoverySuggestion, errors[0].toString()).forEach {
            it.orEmpty() shouldNotContain "uthor"
        }
        UploadHeaders.failure(mapOf("author" to "Ana", "camera-author" to "Bo"), null).shouldBeNull()
    }

    @Test
    fun `the names are checked sorted, before the content type, so the same metadata reports the same name`() {
        // Given: two bad names, inserted in either order, and a bad content type
        val first = linkedMapOf("z z" to "1", "a:a" to "2")
        val second = linkedMapOf("a:a" to "2", "z z" to "1")

        // When
        val errors = listOf(first, second).map { UploadHeaders.failure(it, "image/jpég").shouldNotBeNull().message }

        // Then: both report "a:a"'s colon, the first name sorted, not the content type
        errors.distinct() shouldBe listOf(
            "A metadata name has the character U+003A, which a header name can't hold, and metadata is sent as headers."
        )
    }
}
