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
package com.amplifyframework.storage.s3.client.support

import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A URL's query parameters as sent, still percent-encoded, in order. */
internal val URL.queryParameters: List<Pair<String, String>>
    get() = query.orEmpty().split('&').filter { it.isNotEmpty() }.map {
        it.substringBefore('=') to it.substringAfter('=', "")
    }

/** The percent-encoded value of the URL's query parameter [name]; fails unless it has exactly one. */
internal fun URL.parameter(name: String): String = queryParameters.single { it.first == name }.second

/**
 * The SigV4 signature S3 expects on a query-signed URL sent as [method] with only the `host` header, recomputed
 * independently of the SDK from the URL's own date, credential scope and parameters, and [secretAccessKey]: the path as
 * sent, the query in byte order without `X-Amz-Signature`, and an unsigned payload.
 */
internal fun expectedQuerySignature(url: URL, method: String, secretAccessKey: String): String {
    val parameters = url.queryParameters
    // "<access key>/<date>/<region>/s3/aws4_request"; the scope is everything after the access key.
    val scope = URLDecoder.decode(url.parameter("X-Amz-Credential"), "UTF-8").substringAfter('/')
    val host = if (url.port == -1) url.host else "${url.host}:${url.port}"
    val canonicalQuery = parameters.filter { it.first != "X-Amz-Signature" }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .joinToString("&") { "${it.first}=${it.second}" }
    val canonicalRequest =
        listOf(method, url.path, canonicalQuery, "host:$host", "", "host", "UNSIGNED-PAYLOAD").joinToString("\n")
    val stringToSign =
        listOf(
            "AWS4-HMAC-SHA256",
            url.parameter("X-Amz-Date"),
            scope,
            sha256(canonicalRequest).hex()
        ).joinToString("\n")
    val signingKey = scope.split('/').fold("AWS4$secretAccessKey".encodeToByteArray()) { key, part -> hmac(key, part) }
    return hmac(signingKey, stringToSign).hex()
}

private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())

private fun hmac(key: ByteArray, text: String): ByteArray =
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.encodeToByteArray())

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
