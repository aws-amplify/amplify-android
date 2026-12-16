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

import aws.sdk.kotlin.services.s3.listObjectsV2
import aws.sdk.kotlin.services.s3.model.EncodingType
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Response
import aws.sdk.kotlin.services.s3.model.Object as S3Object
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ListOptions
import com.amplifyframework.storage.s3.client.S3ListResult
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3SubpathStrategy
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.client.toKotlinInstant
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.net.URLDecoder

/**
 * list's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the delimiter and the page size,
 * then the bucket and the prefix, so an invalid one sends nothing and resolves no credentials, then one ListObjectsV2
 * page; a page S3 marks truncated without a token fails rather than end the caller's paging early.
 */
internal suspend fun AmplifyS3Client.listShell(
    path: S3Path,
    options: S3ListOptions
): Result<S3ListResult, AmplifyS3Exception> = core.request {
    val delimiter = options.subpathStrategy.delimiter()
    checkPageSize(options.pageSize)
    val scope = core.context.buckets.scope(options.bucket, accelerate = false)
    val prefix = core.context.pathResolver().prefix(path)
    val page = core.listPage(scope, prefix, delimiter, options.pageSize, options.nextToken)
    S3ListResult(page.items, page.excludedSubpaths, page.checkedNextToken())
}

/**
 * The delimiter ListObjectsV2 sends: none for [S3SubpathStrategy.Include], and Exclude's as given.
 *
 * @throws AmplifyS3ValidationException for an Exclude delimiter that is empty or has an unpaired UTF-16 surrogate.
 */
internal fun S3SubpathStrategy.delimiter(): String? = when (this) {
    S3SubpathStrategy.Include -> null
    is S3SubpathStrategy.Exclude -> delimiter.also(::checkDelimiter)
}

private fun checkDelimiter(delimiter: String) {
    if (delimiter.isEmpty()) {
        throw AmplifyS3ValidationException(
            "The delimiter is empty.",
            "Pass a delimiter such as \"/\", or use S3SubpathStrategy.Include."
        )
    }
    // Strict, as PathResolver checks a key, since the SDK sends an unpaired surrogate as "?".
    try {
        delimiter.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        throw AmplifyS3ValidationException(
            "The delimiter has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
            "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK would send " +
                "it as \"?\", so S3 would group keys at another delimiter."
        )
    }
}

/**
 * One ListObjectsV2 page, its keys and prefixes decoded.
 *
 * @property nextToken S3's `NextContinuationToken`, or null when it sent none or an empty one, which ends a listing as
 *   the SDK's own paginator says.
 * @property isTruncated Whether S3 marked the page truncated; false when it left the element out.
 */
internal data class ListPage(
    val items: List<S3Item>,
    val excludedSubpaths: List<String>,
    val nextToken: String?,
    val isTruncated: Boolean
) {
    /**
     * [nextToken], which S3 sends only on a truncated page, as is.
     *
     * @throws AmplifyS3UnknownException for a page marked truncated without one, since the listing would end early.
     */
    fun checkedNextToken(): String? {
        if (isTruncated && nextToken == null) {
            throw AmplifyS3UnknownException(
                "S3's list response is marked truncated but has no continuation token.",
                "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 " +
                    "sends a continuation token with every truncated page."
            )
        }
        return nextToken
    }
}

/**
 * One ListObjectsV2 page of the keys that start with [prefix], in [scope]'s bucket, through its region's SDK client,
 * never accelerated (D33). It asks S3 to URL-encode the keys and prefixes it sends, as Swift must for a key that XML 1.0
 * can't carry, so both clients read a page alike; the SDK's own XML parser would read such a key either way.
 *
 * @param delimiter Groups keys below it into excluded subpaths; null lists them as items.
 * @param pageSize Sent as `max-keys`; null sends none, and S3 returns up to 1,000 entries.
 * @param token The previous page's token; null reads the first page.
 * @throws AmplifyS3Exception what [ClientCore.perform] throws, and [AmplifyS3UnknownException] for an object without a
 *   key or with an empty one.
 */
internal suspend fun ClientCore.listPage(
    scope: ScopeKey,
    prefix: String,
    delimiter: String?,
    pageSize: Int?,
    token: String?
): ListPage {
    val response = perform(S3Action.LIST) {
        context.buckets.client(scope, accelerate = false).listObjectsV2 {
            bucket = scope.bucket
            this.prefix = prefix
            this.delimiter = delimiter
            maxKeys = pageSize
            continuationToken = token
            encodingType = EncodingType.Url
        }
    }
    return response.toPage()
}

private fun checkPageSize(pageSize: Int) {
    if (pageSize < 1) {
        throw AmplifyS3ValidationException(
            "pageSize is $pageSize; it must be at least 1.",
            "Pass the most entries a page can hold, such as 1000, the most S3 returns on one page."
        )
    }
}

// Decoded only when S3 says it encoded them, as botocore does: a server that ignores encoding-type sends keys as they
// are, and decoding would turn their "+" into a space.
private fun ListObjectsV2Response.toPage(): ListPage {
    val decode: (String) -> String = if (encodingType == EncodingType.Url) ::decoded else { value -> value }
    return ListPage(
        items = contents.orEmpty().map { it.toItem(decode) },
        // As in V2 and Swift, a common prefix without a Prefix is skipped.
        excludedSubpaths = commonPrefixes.orEmpty().mapNotNull { it.prefix?.let(decode) },
        nextToken = nextContinuationToken?.ifEmpty { null },
        isTruncated = isTruncated == true
    )
}

// A list returns no content type, metadata or version ID; the SDK has already failed the call on a Size or
// LastModified it couldn't parse. The SDK reads an empty Key as "", which names no object either.
private fun S3Object.toItem(decode: (String) -> String): S3Item {
    val key = key?.ifEmpty { null } ?: throw AmplifyS3UnknownException(
        "S3's list response has an object without a key.",
        "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 sends " +
            "every object's key."
    )
    return S3Item(path = decode(key), size = size, lastModified = lastModified?.toKotlinInstant(), eTag = eTag)
}

// S3's url encoding: "+" is a space, then each percent-escape a UTF-8 byte; a value with a malformed escape is kept as
// sent. Android's decoder refuses a non-hex digit after "%", where the JDK's, which unit tests run on, reads "%+1" as
// U+0001.
private fun decoded(value: String): String = try {
    // The Charset overload is API 33.
    URLDecoder.decode(value, Charsets.UTF_8.name())
} catch (e: IllegalArgumentException) {
    value
}
