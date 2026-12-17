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

/**
 * The cause an AmplifyS3Exception carries for a foreign throwable: its class name and stack trace, never its message,
 * which can hold a key, a path or file text.
 */
internal class RedactedCause(original: Throwable) : Throwable(null, null) {
    /** The original's class name, such as `java.io.IOException`. */
    val className: String = original.javaClass.name

    // Private and transient, with no getter: neither Java serialization nor a bean serializer such as Jackson sees it.
    @Transient
    private val raw: Throwable? = original

    init {
        stackTrace = original.stackTrace
    }

    /** The original, never rendered, for this module and a later internal accessor; null in a deserialized copy. */
    internal fun original(): Throwable? = raw

    // The error mapper (PR 05) adds S3's status, code, request IDs and retryable flag, and a surrogate of the cause.
    override fun toString(): String = "RedactedCause(className=$className)"
}
