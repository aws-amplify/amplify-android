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
 * Server-side encryption for uploads; null in the options uses the bucket's default. A class, not an enum, so more
 * kinds (DSSE) can be added without breaking a `when`. Sent on PutObject and CreateMultipartUpload, never on parts.
 */
@ExperimentalAmplifyApi
class S3ServerSideEncryption private constructor(internal val algorithm: String, internal val keyId: String?) {
    override fun equals(other: Any?): Boolean =
        other is S3ServerSideEncryption && other.algorithm == algorithm && other.keyId == keyId

    override fun hashCode(): Int = 31 * algorithm.hashCode() + (keyId?.hashCode() ?: 0)

    override fun toString(): String = "S3ServerSideEncryption($algorithm${if (keyId != null) ", keyId" else ""})"

    companion object {
        /** SSE-S3, "AES256". */
        @JvmField
        val AES256: S3ServerSideEncryption = S3ServerSideEncryption("AES256", null)

        /** SSE-KMS with the AWS managed key, "aws:kms". */
        @JvmField
        val AWS_KMS: S3ServerSideEncryption = S3ServerSideEncryption("aws:kms", null)

        /**
         * SSE-KMS with a customer managed key; an upload with a [keyId] that is empty or not printable ASCII fails with
         * a validation error; needs `kms:GenerateDataKey`, and `kms:Decrypt` for multipart.
         */
        @JvmStatic
        fun awsKms(keyId: String): S3ServerSideEncryption = S3ServerSideEncryption("aws:kms", keyId)
    }
}
