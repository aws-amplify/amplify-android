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
import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.http.HttpException

/**
 * The cause an AmplifyS3Exception carries for a foreign throwable: its class name, the SDK's non-identifying details
 * and its stack trace, never its message, which can hold a key, a path, a URL or S3's text. Its own cause is a
 * RedactedCause of the original's, for at most [MAX_DEPTH] throwables of the chain.
 */
internal class RedactedCause private constructor(original: Throwable, depth: Int) :
    Throwable(null, original.cause?.let { surrogate(it, depth + 1) }) {

    constructor(original: Throwable) : this(original, depth = 1)

    /** The original's class name, such as `java.io.IOException`. */
    val className: String = original.javaClass.name

    /** A service error's HTTP status. */
    val statusCode: Int? = (original as? ServiceException)?.httpResponse?.status?.value

    /** A service error's code, such as `NoSuchKey`; null when the service sent none. */
    val errorCode: String? = (original as? ServiceException)?.sentErrorCode

    /** A service error's request ID. */
    val requestId: String? = (original as? ServiceException)?.sdkErrorMetadata?.requestId

    /** An S3 error's extended request ID (`x-amz-id-2`). */
    val extendedRequestId: String? = (original as? S3Exception)?.sdkErrorMetadata?.requestId2

    /** An HTTP engine failure's `HttpErrorCode`, such as `SOCKET_TIMEOUT`. */
    val httpErrorCode: String? = (original as? HttpException)?.errorCode?.name

    /** True when the SDK marked the original retryable; null otherwise, since the SDK leaves S3's errors unmarked. */
    val retryable: Boolean? = (original as? SdkBaseException)?.sdkErrorMetadata?.isRetryable?.takeIf { it }

    // Private and transient, with no getter: neither Java serialization nor a bean serializer such as Jackson sees it.
    @Transient
    private val raw: Throwable? = original

    init {
        stackTrace = original.stackTrace
    }

    /** The original, never rendered, for this module and a later internal accessor; null in a deserialized copy. */
    internal fun original(): Throwable? = raw

    /** The class name and each detail the original has, which is what a stack trace prints for this cause. */
    override fun toString(): String {
        val details = listOf(
            "statusCode" to statusCode,
            "errorCode" to errorCode,
            "requestId" to requestId,
            "extendedRequestId" to extendedRequestId,
            "httpErrorCode" to httpErrorCode,
            "retryable" to retryable
        ).mapNotNull { (name, value) -> value?.let { "$name=$it" } }
        return (listOf("className=$className") + details).joinToString(prefix = "RedactedCause(", postfix = ")")
    }

    companion object {
        /** How many throwables of a cause chain get a surrogate; the rest, a cycle's repeats included, are dropped. */
        const val MAX_DEPTH = 8

        private fun surrogate(cause: Throwable, depth: Int): RedactedCause? =
            if (depth > MAX_DEPTH) null else RedactedCause(cause, depth)
    }
}
