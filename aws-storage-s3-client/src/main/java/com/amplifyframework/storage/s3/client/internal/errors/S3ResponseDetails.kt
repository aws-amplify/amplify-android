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
package com.amplifyframework.storage.s3.client.internal.errors

import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.storage.s3.client.internal.client.hasOnlyRegionCharacters

/**
 * What an S3 error response said, read from the SDK's [S3Exception] before its cause is redacted. S3's message is kept
 * only to classify: it can hold the key or the identity ID, so nothing renders it.
 */
internal class S3ResponseDetails private constructor(
    val statusCode: Int,
    /** S3's code, or null when S3 sent none; the SDK gives a bodiless 404 the code `NotFound`. */
    val errorCode: String?,
    private val message: String?,
    /** The `x-amz-bucket-region` header, when it names a region. */
    val bucketRegion: String?,
    /** The error body's `Region`, which S3 expected the signature for; read for the signature-format codes only. */
    val expectedRegion: String?,
    /** Whether the SDK couldn't read the error body as S3's XML. */
    val isUnreadable: Boolean
) {
    /** "S3 returned HTTP 404 NoSuchKey.", or "… with no error code."; never S3's message. */
    val summary: String
        get() = if (errorCode == null) {
            "S3 returned HTTP $statusCode with no error code."
        } else {
            "S3 returned HTTP $statusCode $errorCode."
        }

    /**
     * Whether S3 blames the signing region: the region header, then the body's `Region`, then S3's message saying
     * "region", case-sensitively, since a malformed credential's message holds a `REGION` placeholder.
     */
    val blamesRegion: Boolean
        get() = bucketRegion != null || expectedRegion != null || message?.contains("region") == true

    /** The bucket's region to name: the header's, else the body's. */
    val namedRegion: String?
        get() = bucketRegion ?: expectedRegion

    /** Whether S3's message contains [text]; for classification only. */
    fun messageContains(text: String): Boolean = message?.contains(text) == true

    // Never the message.
    override fun toString(): String = "S3ResponseDetails(statusCode=$statusCode, errorCode=$errorCode)"

    companion object {
        /** The SDK's message for an error body it couldn't parse, from each S3 operation's deserializer. */
        private const val UNPARSABLE_BODY = "Failed to parse response as restXml error"

        /** S3's codes for a malformed signature, in a header or a presigned query. */
        val signatureFormatCodes = setOf("AuthorizationHeaderMalformed", "AuthorizationQueryParametersError")

        /** S3's response inside [error]; null for anything but an [S3Exception] that carries an HTTP response. */
        fun of(error: Throwable): S3ResponseDetails? {
            val exception = error as? S3Exception ?: return null
            val response = exception.httpResponse ?: return null
            val errorCode = exception.sentErrorCode
            return S3ResponseDetails(
                statusCode = response.status.value,
                errorCode = errorCode,
                message = exception.sdkErrorMetadata.errorMessage,
                bucketRegion = response.headers["x-amz-bucket-region"]?.asRegion(),
                expectedRegion = if (errorCode in signatureFormatCodes) response.bodyRegion() else null,
                isUnreadable = errorCode == null && exception.message.startsWith(UNPARSABLE_BODY)
            )
        }
    }
}

/** The HTTP response a service error carries, if any. */
internal val ServiceException.httpResponse: HttpResponse?
    get() = sdkErrorMetadata.protocolResponse as? HttpResponse

/**
 * The code the service sent, or null: for a bodiless error response the SDK makes one from the status, such as
 * "403: Forbidden", except `NotFound` for a 404, which is kept.
 */
internal val ServiceException.sentErrorCode: String?
    get() = sdkErrorMetadata.errorCode?.takeUnless { it == httpResponse?.status?.toString() }

// S3 sends a small, flat error body; a larger one isn't read.
private const val MAX_ERROR_BODY_BYTES = 64 * 1024

// Longer than any region's name; a longer value isn't one.
private const val MAX_REGION_LENGTH = 64

// One quantifier over a class without `<`, so a hostile body is matched in linear time; the value is trimmed after.
private val regionElement = Regex("<Region>([^<]*)</Region>")

/**
 * The `Region` in the error body, which the SDK keeps in the response it attaches. A pattern rather than an XML
 * parser, so no entity or DTD is ever resolved; a value that doesn't read as a region is dropped.
 */
private fun HttpResponse.bodyRegion(): String? {
    val bytes = (body as? HttpBody.Bytes)?.bytes() ?: return null
    if (bytes.size > MAX_ERROR_BODY_BYTES) return null
    return regionElement.find(bytes.decodeToString())?.groupValues?.get(1)?.trim()?.asRegion()
}

// Only a region-shaped value may reach a message.
private fun String.asRegion(): String? =
    takeIf { it.isNotEmpty() && it.length <= MAX_REGION_LENGTH && it.hasOnlyRegionCharacters() }
