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
package com.amplifyframework.storage.s3.client.internal.api

import aws.sdk.kotlin.services.s3.copyObject
import aws.sdk.kotlin.services.s3.model.MetadataDirective
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3CopyOptions
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.client.toKotlinInstant
import com.amplifyframework.storage.s3.client.internal.errors.S3Action

/**
 * copy's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the source's bucket, then the
 * destination's, then the source's path and the destination's with one identity ID, then the copy's own two checks, so
 * an invalid one sends nothing and resolves no credentials; then one CopyObject through the destination's regional
 * client, never accelerated (D33). S3 reads the source itself, so the source's region is never used.
 */
internal suspend fun AmplifyS3Client.copyShell(
    source: S3Path,
    destination: S3Path,
    options: S3CopyOptions
): Result<S3Item, AmplifyS3Exception> = core.request {
    val buckets = core.context.buckets
    val from = buckets.scope(options.sourceBucket, accelerate = false, passedAs = "S3CopyOptions.sourceBucket")
    val to = buckets.scope(options.destinationBucket, accelerate = false, passedAs = "S3CopyOptions.destinationBucket")
    // One resolver for both paths, so the identity ID provider is asked at most once.
    val resolver = core.context.pathResolver()
    val sourceKey = resolver.key(source)
    val destinationKey = resolver.key(destination)
    checkCopy(from.bucket, sourceKey, to.bucket, destinationKey)
    val response = core.perform(S3Action.COPY) {
        buckets.client(to, accelerate = false).copyObject {
            bucket = to.bucket
            key = destinationKey
            copySource = copySource(from.bucket, sourceKey)
            // S3's default, sent so the copy keeps the source's content type and metadata whatever the default.
            metadataDirective = MetadataDirective.Copy
        }
    }
    // All S3 says about the copy; a date the SDK can't parse has already failed the call as an unknown error.
    val result = response.copyObjectResult
    S3Item(
        path = destinationKey,
        lastModified = result?.lastModified?.toKotlinInstant(),
        eTag = result?.eTag,
        versionId = response.versionId
    )
}

/**
 * Refuses, before any request, what S3 would refuse with a 400 whose reason only its message gives: a copy onto the
 * source itself, the same bucket name and key, since copy sends no change; then a source bucket given as an ARN, which
 * a copy source would have to name in another form. Neither text names the key or the ARN.
 *
 * @throws AmplifyS3ValidationException for the first of the two.
 */
private fun checkCopy(sourceBucket: String, sourceKey: String, destinationBucket: String, destinationKey: String) {
    if (sourceBucket == destinationBucket && sourceKey == destinationKey) {
        throw AmplifyS3ValidationException(
            "The source and the destination are the same object.",
            "Pass another destination key or bucket: copy changes none of the object's metadata, so S3 refuses to " +
                "copy an object onto itself."
        )
    }
    if (sourceBucket.startsWith(ARN_PREFIX)) {
        throw AmplifyS3ValidationException(
            "The source bucket is an ARN, which copy can't name as its source.",
            "Pass the source bucket's name, or its access point's alias, in S3CopyOptions.sourceBucket."
        )
    }
}

/**
 * The `x-amz-copy-source` value: [bucket], "/", and [key]'s UTF-8 with every byte but RFC 3986's unreserved characters
 * and "/" percent-encoded in upper-case hex. The SDK sends the header as given and S3 decodes it once, so a "%" left as
 * it is would start an escape and a "?" a version ID; "+" is encoded so that no decoder reads it as a space. A bucket
 * name S3 allows has only unreserved characters, so it goes as it is.
 */
private fun copySource(bucket: String, key: String): String = buildString {
    append(bucket).append('/')
    // PathResolver has refused an unpaired surrogate, so the key's UTF-8 is the key.
    key.encodeToByteArray().forEach { byte ->
        val value = byte.toInt() and BYTE_MASK
        val char = value.toChar()
        if (char.isUnescaped()) {
            append(char)
        } else {
            append('%').append(HEX_DIGITS[value shr NIBBLE_BITS]).append(HEX_DIGITS[value and NIBBLE_MASK])
        }
    }
}

// RFC 3986's unreserved characters, and the "/" that separates a key's segments.
private fun Char.isUnescaped() = this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "-._~/"

private const val ARN_PREFIX = "arn:"
private const val HEX_DIGITS = "0123456789ABCDEF"
private const val BYTE_MASK = 0xFF
private const val NIBBLE_BITS = 4
private const val NIBBLE_MASK = 0xF
