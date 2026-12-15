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
package com.amplifyframework.storage.s3.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi

/**
 * The path of an object in a bucket: a literal key, or one built from the identity ID. Equal only to itself, since
 * it can hold a function; resolved and checked per operation, never when created.
 */
@ExperimentalAmplifyApi
class S3Path private constructor(internal val source: Source) {
    internal sealed interface Source {
        class Literal(val path: String) : Source
        class IdentityBased(val resolver: (identityId: String) -> String) : Source
    }

    companion object {
        /**
         * A literal object key, used verbatim, never trimmed; an empty key, one starting with "/", one with an
         * unpaired UTF-16 surrogate, one longer than 1,024 UTF-8 bytes, or one with a `.` or `..` path segment fails
         * its operation with [AmplifyS3ValidationException].
         */
        @JvmStatic
        fun fromString(path: String): S3Path = S3Path(Source.Literal(path))

        /**
         * A key [resolver] builds from the ID [IdentityIdProvider] returns, asked once per operation and shared by its
         * paths, then checked as [fromString]'s; without a provider the operation fails with a configuration error.
         * If [resolver] throws an exception or returns null, the operation fails with [AmplifyS3ValidationException];
         * for a throw, its cause keeps only the class and stack trace of what was thrown.
         */
        @JvmStatic
        fun fromIdentityId(resolver: (identityId: String) -> String): S3Path = S3Path(Source.IdentityBased(resolver))
    }
}
