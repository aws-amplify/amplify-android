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
import java.util.Locale

/**
 * D17's header rules, as Swift's multipart route has them, for every upload route: PutObject and CreateMultipartUpload
 * send the content type and metadata as headers. A metadata name must be an HTTP token, which OkHttp alone doesn't
 * ensure (`:` and `;` pass and corrupt the request, spike J1); of names that differ only in case, which headers can't
 * tell apart, only the first in sorted order is sent. A value outside printable ASCII goes as one RFC 2047 encoded word
 * of its UTF-8, since S3 would store raw UTF-8 as its ISO-8859-1 reading and a CR or LF can't be sent; any other goes
 * as given, an encoded word in it included, which S3 may decode before storing it. A content type must be printable
 * ASCII. No text names a metadata name, a value or the content type, only a code point.
 */
internal object UploadHeaders {
    /** What an upload sends without a content type of its own. */
    const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

    /** [contentType], or [DEFAULT_CONTENT_TYPE] for none. */
    fun contentType(contentType: String?): String = contentType ?: DEFAULT_CONTENT_TYPE

    /**
     * The validation error for what an upload can't send as headers, the first in this order: a metadata name, the
     * names sorted so the same metadata always reports the same one, then the content type; null if all can be sent.
     */
    fun failure(metadata: Map<String, String>, contentType: String?): AmplifyS3ValidationException? {
        for (name in metadata.keys.sorted()) {
            if (name.isEmpty()) {
                return AmplifyS3ValidationException(
                    "A metadata name is empty, and metadata is sent as headers, whose names can't be empty.",
                    NAME_SUGGESTION
                )
            }
            name.firstCodePoint { !it.isTokenCharacter() }?.let { codePoint ->
                return AmplifyS3ValidationException(
                    "A metadata name has the character ${codePoint.asCodePoint()}, which a header name can't hold, " +
                        "and metadata is sent as headers.",
                    NAME_SUGGESTION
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
        return null
    }

    /**
     * The metadata as its `x-amz-meta-` headers carry it: each value as [headerValue] has it, and of names that differ
     * only in case only the first in sorted order, with its value, as Swift keeps a response's headers. The SDK would
     * send the others as more values of one header, which S3 would store joined.
     */
    fun encoded(metadata: Map<String, String>): Map<String, String> {
        val sent = LinkedHashMap<String, String>()
        val names = HashSet<String>()
        for (name in metadata.keys.sorted()) {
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
