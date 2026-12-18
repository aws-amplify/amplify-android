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
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.Test

/**
 * D17's header rules: RFC 2047 values, HTTP-token names, printable-ASCII content types and KMS key IDs, S3's 2,048
 * bytes of metadata as sent, and texts with no value.
 */
class UploadHeadersTest {
    private val nameSuggestion = "Use metadata names of ASCII letters, digits and hyphens, such as \"camera-model\"."

    @Test
    fun `printable ASCII goes as it is, and any other value as one encoded word of its UTF-8`() {
        // Given: printable ASCII from a space to a tilde, an empty value, and text that isn't an encoded word; values
        // with a space at either end, which OkHttp trims, as Swift sends them; and values holding an encoded word,
        // which S3 may decode, as Swift sends them too; then values outside printable ASCII: Latin-1, a CR and an LF,
        // a tab, DEL, a control character and a character outside the BMP
        val asIs = listOf(
            "Canon EOS R5",
            "",
            "a !\"#\$%&'()*+,-./0123456789:;<=>?@AZ[\\]^_`az{|}~",
            "=?",
            "a=?b?c",
            "=?UTF-8?X?SGk=?=",
            " Draft",
            "Draft ",
            " ",
            "=?UTF-8?B?SGk=?=",
            "note: =?iso-8859-1?q?caf=E9?= here"
        )
        val encoded = listOf(
            "café",
            "line\r\nbreak",
            "tab\there",
            "del\u007F",
            "nul\u0000",
            "camera 📷"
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
        UploadHeaders.failure(tokens, "text/plain; charset=utf-8", null).shouldBeNull()
        UploadHeaders.failure(emptyMap(), null, null).shouldBeNull()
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
                val error = UploadHeaders.failure(mapOf(name to "value"), null, null).shouldNotBeNull()
                error.message shouldBe "A metadata name has the character $codePoint, which a header name can't " +
                    "hold, and metadata is sent as headers."
                error.recoverySuggestion shouldBe nameSuggestion
                listOf(error.message, error.recoverySuggestion, error.toString()).forEach {
                    it.orEmpty() shouldNotContain name
                }
            }
        }
        UploadHeaders.failure(mapOf("" to "value"), null, null).shouldNotBeNull().message shouldBe
            "A metadata name is empty, and metadata is sent as headers, whose names can't be empty."
        contentTypes.forEach { (contentType, codePoint) ->
            withClue(contentType) {
                val error = UploadHeaders.failure(emptyMap(), contentType, null).shouldNotBeNull()
                error.message shouldBe "The content type has the character $codePoint, which can't be sent: the " +
                    "content type is sent as a header, which carries printable ASCII only."
                error.recoverySuggestion shouldBe "Pass a media type of ASCII characters, such as \"image/jpeg\"."
                error.message.orEmpty() shouldNotContain contentType
            }
        }
    }

    @Test
    fun `names that differ only in case send one header, the first in sorted order`() {
        // Given: two names a header can't tell apart, among others, inserted in either order
        val first = linkedMapOf("Author" to "Ana", "camera" to "X100", "author" to "Bo")
        val second = linkedMapOf("author" to "Bo", "camera" to "X100", "Author" to "Ana")

        // When
        val sent = listOf(first, second).map(UploadHeaders::encoded)

        // Then: `failure` refuses neither unless the multipart route asks it to (c7588e4c4, the next test), as Swift's
        // one PUT refuses neither; in either order only the name first in sorted order goes, with its value, as Swift
        // keeps one of a response's headers; a name that only contains another differs from it
        listOf(first, second).forEach { UploadHeaders.failure(it, null, null).shouldBeNull() }
        sent.forEach { it shouldBe mapOf("Author" to "Ana", "camera" to "X100") }
        UploadHeaders.encoded(mapOf("author" to "Ana", "camera-author" to "Bo")) shouldBe
            mapOf("author" to "Ana", "camera-author" to "Bo")
    }

    @Test
    fun `the multipart route refuses names equal but for case as each name is checked, before the other headers`() {
        // Given: Swift's c7588e4c4, whose multipart route checks each sorted name's case right after its characters,
        // so after an earlier name's characters but before a later name's, the content type, the KMS key ID and the
        // size: names equal but for case, in either order; the pair beside one more header a request can't carry,
        // with the text that reports it; names that differ in more than case; and names whose characters fail first
        val case = "Two metadata names differ only in case, and a multipart upload sends its metadata as headers, " +
            "whose names ignore case, so it would send only one of them."
        val pair = linkedMapOf("Camera" to "X100", "camera" to "Z9")
        val swapped = linkedMapOf("camera" to "Z9", "Camera" to "X100")
        val semicolon = "A metadata name has the character U+003B, which a header name can't hold, and metadata is " +
            "sent as headers."
        val others: List<Pair<Triple<Map<String, String>, String?, S3ServerSideEncryption?>, String>> = listOf(
            Triple(pair + ("lens;" to "35"), null, null) to semicolon,
            Triple(pair, "image/jpég", null) to "The content type has the character U+00E9",
            Triple(pair, null, S3ServerSideEncryption.awsKms("")) to "The KMS key ID is empty.",
            // 2,049 bytes as one PutObject sends it, "note" dropped
            Triple(mapOf("note" to "y", "Note" to "x".repeat(2_045)), null, null) to "The metadata is 2049 bytes"
        )

        // When / Then: refused, the pair fails in Swift's texts, naming no metadata, in either order
        listOf(pair, swapped).forEach { metadata ->
            UploadHeaders.failure(metadata, null, null, refuseCaseDuplicates = true).shouldNotBeNull().run {
                message shouldBe case
                recoverySuggestion shouldBe "Use metadata names that differ in more than case: S3 stores them in " +
                    "lowercase."
                listOf(message.orEmpty(), recoverySuggestion, toString()).forEach { text ->
                    listOf("amera", "X100", "Z9").forEach { text shouldNotContain it }
                }
            }
        }
        val distinct = mapOf("author" to "Ana", "camera-author" to "Bo")
        UploadHeaders.failure(distinct, null, null, refuseCaseDuplicates = true).shouldBeNull()

        // And: beside a later name's semicolon, a content type, a KMS key ID or a size that fails, the refusal comes
        // first; without it, as on one PutObject, that other check reports
        others.forEach { (headers, other) ->
            val (metadata, contentType, sse) = headers
            withClue(other) {
                UploadHeaders.failure(metadata, contentType, sse, refuseCaseDuplicates = true).shouldNotBeNull()
                    .message shouldBe case
                UploadHeaders.failure(metadata, contentType, sse).shouldNotBeNull().message.orEmpty() shouldContain
                    other
            }
        }

        // And: a name's characters, checked first, report either way: a semicolon sorted before the pair's second,
        // "Aperture;" before both and "aperture;" between them, as Swift's loop reaches it first; and the Kelvin sign,
        // whose lower case is "k", beside "k"
        val characters = listOf(
            pair + ("Aperture;" to "f/2") to semicolon,
            pair + ("aperture;" to "f/2") to semicolon,
            mapOf("k" to "1", "\u212A" to "2") to "A metadata name has the character U+212A, which a header name " +
                "can't hold, and metadata is sent as headers."
        )
        characters.forEach { (metadata, text) ->
            listOf(true, false).forEach { refused ->
                withClue("${metadata.keys}, refused: $refused") {
                    UploadHeaders.failure(metadata, null, null, refused).shouldNotBeNull().message shouldBe text
                }
            }
        }
    }

    @Test
    fun `the multipart route gives the error Swift's loop meets first, its names sorted as Swift sorts them`() {
        // Given: metadata each of whose errors Swift's headerFailure, run on it, gives: names sorted as Swift compares
        // strings, by their NFC forms' code points where those differ before either ends, so a Kelvin sign sorts as
        // "K" and a varia as "`", each between "Camera" and "camera", and a Greek question mark as ";", before both
        // and before "A;"; U+FF1A before U+1F4F7, whose surrogates String.compareTo sorts first; "a" and a combining
        // acute, as "á", after "b;"; and an empty name, which Swift's loop passes, beside the pair and beside each of
        // Swift's later checks failing
        val case = "Two metadata names differ only in case"
        val pair = mapOf("Camera" to "X100", "camera" to "Z9")
        val cases: List<Pair<Triple<Map<String, String>, String?, S3ServerSideEncryption?>, String>> = listOf(
            Triple(pair + ("\u212Aelvin" to "1"), null, null) to "character U+212A",
            Triple(pair + ("\u037Ex" to "1"), null, null) to "character U+037E",
            Triple(mapOf("A;" to "1", "\u037E" to "2"), null, null) to "character U+037E",
            Triple(pair + ("\u1FEF" to "1"), null, null) to "character U+1FEF",
            Triple(mapOf("\uFF1A" to "1", "\uD83D\uDCF7" to "2"), null, null) to "character U+FF1A",
            Triple(mapOf("Z;" to "1", "\u212A" to "2"), null, null) to "character U+212A",
            Triple(mapOf("a\u0301" to "1", "b;" to "2"), null, null) to "character U+003B",
            Triple(pair + ("" to "x"), null, null) to case,
            Triple(mapOf("" to "x", "lens;" to "35"), null, null) to "character U+003B",
            Triple(mapOf("" to "x"), "image/jpég", null) to "The content type has the character U+00E9",
            Triple(mapOf("" to "x"), null, S3ServerSideEncryption.awsKms("")) to "The KMS key ID is empty.",
            Triple(mapOf("" to "x".repeat(2_049)), null, null) to "The metadata is 2049 bytes"
        )

        // When / Then: the multipart route reports Swift's error for each
        cases.forEachIndexed { row, (headers, text) ->
            val (metadata, contentType, sse) = headers
            withClue("row $row: $text") {
                UploadHeaders.failure(metadata, contentType, sse, refuseCaseDuplicates = true).shouldNotBeNull()
                    .message.orEmpty() shouldContain text
            }
        }

        // And: an empty name with nothing else to refuse still fails, on either route: Android's own rule (PR 19)
        listOf(true, false).forEach { refused ->
            UploadHeaders.failure(mapOf("" to "x"), null, null, refused).shouldNotBeNull().message shouldBe
                "A metadata name is empty, and metadata is sent as headers, whose names can't be empty."
        }
    }

    @Test
    fun `where one name's NFC form begins another's, the shorter sorts first, as Android's own order`() {
        // Given: a Kelvin sign, whose NFC form "K" begins "KA", "Ka" and "K;". Once one NFC form ends, Swift's String
        // compares the names' UTF-8 lengths, which can be cyclic, so no Comparator follows it: Swift's loop meets "KA"
        // and "Ka" first and reports their case, or "K;" first and reports its semicolon
        val kelvin = "\u212A"
        val rows = listOf(mapOf(kelvin to "1", "KA" to "2", "Ka" to "3"), mapOf(kelvin to "1", "K;" to "2"))

        // When / Then: the multipart route meets the Kelvin sign first and reports it, refusing what Swift refuses
        rows.forEach { metadata ->
            withClue(metadata.keys) {
                UploadHeaders.failure(metadata, null, null, refuseCaseDuplicates = true).shouldNotBeNull()
                    .message shouldBe "A metadata name has the character U+212A, which a header name can't hold, " +
                    "and metadata is sent as headers."
            }
        }
    }

    @Test
    fun `the names are checked sorted, before the content type, so the same metadata reports the same name`() {
        // Given: two bad names, inserted in either order, and a bad content type
        val first = linkedMapOf("z z" to "1", "a:a" to "2")
        val second = linkedMapOf("a:a" to "2", "z z" to "1")

        // When
        val errors = listOf(first, second).map {
            UploadHeaders.failure(it, "image/jpég", null).shouldNotBeNull().message
        }

        // Then: both report "a:a"'s colon, the first name sorted, not the content type
        errors.distinct() shouldBe listOf(
            "A metadata name has the character U+003A, which a header name can't hold, and metadata is sent as headers."
        )
    }

    @Test
    fun `metadata over S3's 2,048 bytes fails, counting an encoded value at its encoded size and end spaces`() {
        // Given: S3 counts the names and the values as sent, an RFC 2047 word at its encoded size (Swift's
        // 90a848d4f): "description" with 560 "東", 1,691 bytes of UTF-8 but 2,263 as sent; "note" with 508 "東"
        // (2,048) and 509 (2,052); "a" with 1,000 "x" beside "b" with 1,046 "y" (2,048) and 1,047 (2,049); names
        // that differ only in case, of which only the first in sorted order is sent (PR 19), "Note" with 1,000 "x"
        // beside "note" with 2,000 "y" (1,004 as sent, 3,008 given) and "Note" with 2,045 "x" beside "note" with one
        // (2,049 as sent); and "ab" with 2,046 "x" and a space, which OkHttp trims, but Swift counts (2,049)
        val east = "東"
        val cases = listOf(
            mapOf("description" to east.repeat(560)) to 2_263,
            mapOf("note" to east.repeat(508)) to null,
            mapOf("note" to east.repeat(509)) to 2_052,
            mapOf("a" to "x".repeat(1_000), "b" to "y".repeat(1_046)) to null,
            mapOf("a" to "x".repeat(1_000), "b" to "y".repeat(1_047)) to 2_049,
            mapOf("Note" to "x".repeat(1_000), "note" to "y".repeat(2_000)) to null,
            mapOf("note" to "y", "Note" to "x".repeat(2_045)) to 2_049,
            mapOf("ab" to "x".repeat(2_046) + " ") to 2_049
        )

        cases.forEach { (metadata, counted) ->
            withClue(metadata.mapValues { it.value.length }) {
                // When
                val error = UploadHeaders.failure(metadata, null, null)

                // Then: 2,048 bytes go, counted as Swift counts them; more fail with validation, whose texts give the
                // size, never the metadata
                if (counted == null) {
                    error.shouldBeNull()
                } else {
                    error.shouldNotBeNull().run {
                        message shouldBe "The metadata is $counted bytes as it is sent; S3 takes at most 2048 bytes " +
                            "of metadata names and values."
                        recoverySuggestion shouldBe "Shorten the metadata. A value that isn't printable ASCII is " +
                            "sent RFC 2047-encoded, as about 4/3 of its UTF-8 bytes plus 12, so ASCII values take " +
                            "the fewest."
                        listOf(message.orEmpty(), recoverySuggestion, toString()).forEach {
                            it shouldNotContain east
                            it shouldNotContain "xxx"
                            it shouldNotContain "description"
                            it.lowercase() shouldNotContain "note"
                        }
                    }
                }
            }
        }
        UploadHeaders.failure(mapOf("description" to east.repeat(560)), null, null).shouldNotBeNull().message
            .shouldContain("2263")
    }

    @Test
    fun `a KMS key ID a header can't carry, or an empty one, is validation, and the size comes after the key`() {
        // Given: SSE-KMS key IDs with a pasted curly quote and a no-break space, an empty one, and good ones (Swift's
        // 2ef9ea7c9); SSE-S3 and the AWS managed key carry none
        val cases = listOf(
            "alias/my\u2019key" to "The KMS key ID has the character U+2019, which can't be sent: the KMS key ID " +
                "is sent as a header, which carries printable ASCII only.",
            "alias/my\u00A0key" to "The KMS key ID has the character U+00A0, which can't be sent: the KMS key ID " +
                "is sent as a header, which carries printable ASCII only.",
            "" to "The KMS key ID is empty.",
            "alias/my-key" to null,
            "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab" to null
        )

        cases.forEach { (keyId, text) ->
            withClue(keyId) {
                // When
                val error = UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.awsKms(keyId))

                // Then: each fails with its text, naming the code point, never the key ID
                if (text == null) {
                    error.shouldBeNull()
                } else {
                    error.shouldNotBeNull().message shouldBe text
                    if (keyId.isNotEmpty()) error.toString() shouldNotContain keyId
                }
            }
        }
        UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.awsKms("")).shouldNotBeNull()
            .recoverySuggestion shouldBe
            "Pass the key's ID, ARN, alias name or alias ARN, or use SSE-KMS with the AWS managed key."
        UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.AES256).shouldBeNull()
        UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.AWS_KMS).shouldBeNull()

        // And: with metadata over the limit too, the key ID's error comes first, after the content type's
        val both = UploadHeaders.failure(
            mapOf("a" to "x".repeat(2_048)),
            null,
            S3ServerSideEncryption.awsKms("")
        ).shouldNotBeNull()
        both.message shouldBe "The KMS key ID is empty."
        UploadHeaders.failure(emptyMap(), "image/jpég", S3ServerSideEncryption.awsKms("")).shouldNotBeNull()
            .message.shouldContain("content type")
    }
}
