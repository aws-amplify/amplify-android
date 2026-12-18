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

import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import java.text.Normalizer
import java.util.Locale

/**
 * D17's header rules, as Swift's multipart route has them, for every upload route: PutObject and CreateMultipartUpload
 * send the content type, metadata and SSE's KMS key ID as headers. A metadata name must be an HTTP token, which OkHttp
 * alone doesn't ensure (`:` and `;` pass and corrupt the request, spike J1); of names that differ only in case, which
 * headers can't tell apart, only the first in sorted order is sent, and a multipart upload refuses them before any
 * request ([failure]), as Swift's does. A value outside printable ASCII goes as one RFC 2047 encoded word of its
 * UTF-8, since S3 would store raw UTF-8 as its ISO-8859-1 reading and a CR or LF can't be sent; any other goes as
 * given, an encoded word in it included, which S3 may decode before storing it. A content type and a KMS key ID must be
 * printable ASCII, a key ID not empty; and S3 takes at most 2,048 bytes of metadata, counted as Swift counts it: the
 * names sent, an encoded word at its encoded size, and any other value as given, spaces at either end included, though
 * OkHttp trims them. No text names a metadata name, a value, the content type or the key ID, only a code point or a
 * size.
 */
internal object UploadHeaders {
    /** What an upload sends without a content type of its own. */
    const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

    /**
     * S3's limit on user metadata: the UTF-8 bytes of the names, without `x-amz-meta-`, and of the values as sent.
     * [failure] counts the names and values [encoded] gives, a value's spaces at either end included, as Swift does.
     */
    const val MAXIMUM_METADATA_BYTES = 2_048

    /** [contentType], or [DEFAULT_CONTENT_TYPE] for none. */
    fun contentType(contentType: String?): String = contentType ?: DEFAULT_CONTENT_TYPE

    /**
     * The validation error for what an upload can't send as headers, in Swift's multipart route's order: a metadata
     * name, the names in [nameOrder] so the same metadata always reports the same one, the content type, [sse]'s KMS
     * key ID, then the metadata's size, as [MAXIMUM_METADATA_BYTES] says it is counted; then an empty name, Android's
     * own rule, which Swift's loop passes, so it never hides Swift's error; null if all can be sent. It is the error
     * Swift's route reports wherever the names' NFC forms differ before either ends; where one begins another's and a
     * name isn't in NFC, metadata both clients refuse, it may be another ([nameOrder]). With [refuseCaseDuplicates], a
     * name equal but for case to one sorted before it fails too, checked right after its characters, where Swift's
     * multipart route checks it (c7588e4c4), so before a later name's, the content type, the KMS key ID and the size:
     * only a multipart upload passes it, since its Create would send one of the two ([encoded]). One PutObject sends
     * that one, since Swift's, whose presign gives each name a query item of its own, refuses neither.
     */
    fun failure(
        metadata: Map<String, String>,
        contentType: String?,
        sse: S3ServerSideEncryption?,
        refuseCaseDuplicates: Boolean = false
    ): AmplifyS3ValidationException? {
        val lowercased = HashSet<String>()
        for (name in metadata.keys.sortedWith(nameOrder)) {
            name.firstCodePoint { !it.isTokenCharacter() }?.let { codePoint ->
                return AmplifyS3ValidationException(
                    "A metadata name has the character ${codePoint.asCodePoint()}, which a header name can't hold, " +
                        "and metadata is sent as headers.",
                    NAME_SUGGESTION
                )
            }
            // A token is ASCII, so this is its ASCII lower case, as [encoded] compares names; the text names neither.
            if (refuseCaseDuplicates && !lowercased.add(name.lowercase(Locale.ROOT))) {
                return AmplifyS3ValidationException(
                    "Two metadata names differ only in case, and a multipart upload sends its metadata as headers, " +
                        "whose names ignore case, so it would send only one of them.",
                    "Use metadata names that differ in more than case: S3 stores them in lowercase."
                )
            }
        }
        contentType?.firstCodePoint { !it.isPrintableAscii() }?.let { codePoint ->
            return AmplifyS3ValidationException(
                "The content type has the character ${codePoint.asCodePoint()}, which can't be sent: the content " +
                    "type is sent as a header, which carries printable ASCII only.",
                "Pass a media type of ASCII characters, such as \"image/jpeg\"."
            )
        }
        sse?.keyId?.let { keyId -> keyIdFailure(keyId)?.let { return it } }
        // Swift's count, of the names sent, which are all of them on the multipart route: each value as headerValue
        // gives it, its spaces at either end included.
        val bytes = encoded(metadata).entries.sumOf { (name, value) ->
            name.encodeToByteArray().size + value.encodeToByteArray().size
        }
        if (bytes > MAXIMUM_METADATA_BYTES) {
            // The size only: the text never holds the metadata.
            return AmplifyS3ValidationException(
                "The metadata is $bytes bytes as it is sent; S3 takes at most $MAXIMUM_METADATA_BYTES bytes of " +
                    "metadata names and values.",
                "Shorten the metadata. A value that isn't printable ASCII is sent RFC 2047-encoded, as about 4/3 of " +
                    "its UTF-8 bytes plus 12, so ASCII values take the fewest."
            )
        }
        // Android's own rule, last: Swift's loop passes an empty name, so this never hides Swift's error.
        if (metadata.containsKey("")) {
            return AmplifyS3ValidationException(
                "A metadata name is empty, and metadata is sent as headers, whose names can't be empty.",
                NAME_SUGGESTION
            )
        }
        return null
    }

    // A customer managed key's ID rides a signed header as given, so one a header can't carry would fail the request.
    private fun keyIdFailure(keyId: String): AmplifyS3ValidationException? {
        if (keyId.isEmpty()) {
            return AmplifyS3ValidationException(
                "The KMS key ID is empty.",
                "Pass the key's ID, ARN, alias name or alias ARN, or use SSE-KMS with the AWS managed key."
            )
        }
        val codePoint = keyId.firstCodePoint { !it.isPrintableAscii() } ?: return null
        return AmplifyS3ValidationException(
            "The KMS key ID has the character ${codePoint.asCodePoint()}, which can't be sent: the KMS key ID is " +
                "sent as a header, which carries printable ASCII only.",
            "Pass the key's ID, ARN, alias name or alias ARN as AWS KMS shows it."
        )
    }

    /**
     * The metadata as its `x-amz-meta-` headers carry it: each value as [headerValue] has it, and of names that differ
     * only in case only the first in sorted order, with its value, as Swift keeps a response's headers. The SDK would
     * send the others as more values of one header, which S3 would store joined.
     */
    fun encoded(metadata: Map<String, String>): Map<String, String> {
        val sent = LinkedHashMap<String, String>()
        val names = HashSet<String>()
        for (name in metadata.keys.sortedWith(nameOrder)) {
            // A token is ASCII, so this is its ASCII lower case, as a header's name is compared.
            if (names.add(name.lowercase(Locale.ROOT))) sent[name] = headerValue(metadata.getValue(name))
        }
        return sent
    }

    /**
     * [value] as its header carries it, as Swift's `headerValue` has it: as given if it is printable ASCII, else one
     * RFC 2047 encoded word of its UTF-8, `=?UTF-8?B?<base64>?=`, which S3 decodes to store, and encodes again when it
     * returns a value outside ASCII. A value sent as given loses a space at either end: OkHttp trims it, and the
     * signature, over the trimmed value, still holds (spike J1).
     */
    fun headerValue(value: String): String {
        if (value.firstCodePoint { !it.isPrintableAscii() } == null) return value
        return "=?UTF-8?B?" + value.encodeToByteArray().encodeBase64String() + "?="
    }

    private const val NAME_SUGGESTION =
        "Use metadata names of ASCII letters, digits and hyphens, such as \"camera-model\"."

    // By code point, as Swift compares; String.compareTo puts a character past U+FFFF before U+E000 to U+FFFF.
    private val codePointOrder = Comparator<String> { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val x = a.codePointAt(i)
            val y = b.codePointAt(j)
            if (x != y) return@Comparator x.compareTo(y)
            i += Character.charCount(x)
            j += Character.charCount(y)
        }
        (a.length - i).compareTo(b.length - j)
    }

    // Swift's sort of names, by NFC form, so a Kelvin sign sorts as "K"; then as given, for names Swift holds as one key.
    // Where one NFC form begins another's, the shorter sorts first: Swift's String then compares the names' UTF-8
    // lengths, which can be cyclic, so no Comparator can follow it.
    private val nameOrder: Comparator<String> =
        compareBy(codePointOrder) { name: String -> Normalizer.normalize(name, Normalizer.Form.NFC) }
            .then(codePointOrder)

    // RFC 9110's tchar: an ASCII letter or digit, or one of 15 symbols.
    private const val TOKEN_SYMBOLS = "!#$%&'*+-.^_`|~"

    private fun Int.isTokenCharacter(): Boolean = this < 0x80 &&
        (toChar() in 'a'..'z' || toChar() in 'A'..'Z' || toChar() in '0'..'9' || toChar() in TOKEN_SYMBOLS)

    // A space to a tilde; a tab, a CR, an LF, DEL and anything past ASCII are not.
    private fun Int.isPrintableAscii(): Boolean = this in 0x20..0x7e

    // As removeMany names one: U+ and at least four upper-case hex digits, with no locale.
    private fun Int.asCodePoint(): String = "U+" + toString(HEX).uppercase().padStart(MIN_CODE_POINT_DIGITS, '0')

    private const val HEX = 16
    private const val MIN_CODE_POINT_DIGITS = 4

    // The first code point that [predicate] matches, a surrogate pair read as one; null for none.
    private inline fun String.firstCodePoint(predicate: (Int) -> Boolean): Int? {
        var index = 0
        while (index < length) {
            val codePoint = codePointAt(index)
            if (predicate(codePoint)) return codePoint
            index += Character.charCount(codePoint)
        }
        return null
    }
}
