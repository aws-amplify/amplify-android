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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ListAllOptions
import com.amplifyframework.storage.s3.client.S3ListAllResult
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * listAll's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the delimiter, the bucket and
 * the prefix once, as list checks them, then list's page until one has no token. All or nothing: a failed page, a
 * token seen before in the call or a page marked truncated without one fails it, so no listing is partial or follows
 * a cycle; one with a new token on every page runs until the caller cancels or memory runs out.
 */
internal suspend fun AmplifyS3Client.listAllShell(
    path: S3Path,
    options: S3ListAllOptions
): Result<S3ListAllResult, AmplifyS3Exception> = core.request {
    val delimiter = options.subpathStrategy.delimiter()
    val scope = core.context.buckets.scope(options.bucket, accelerate = false)
    val prefix = core.context.pathResolver().prefix(path)
    val items = mutableListOf<S3Item>()
    val excludedSubpaths = mutableListOf<String>()
    // Every token S3 sent in this call; the SDK's paginator has no such guard, so it would follow a cycle forever.
    val seenTokens = HashSet<String>()
    var token: String? = null
    do {
        // A cancelled caller sends no further page; perform's withContext checks too, but the rule belongs here.
        currentCoroutineContext().ensureActive()
        // No max-keys, so each page holds up to S3's default of 1,000 entries.
        val page = core.listPage(scope, prefix, delimiter, pageSize = null, token)
        token = page.checkedNextToken()
        if (token != null && !seenTokens.add(token)) throw repeatedToken()
        items += page.items
        excludedSubpaths += page.excludedSubpaths
    } while (token != null)
    S3ListAllResult(items, excludedSubpaths)
}

// Never names the token, which a server may build from a key.
private fun repeatedToken() = AmplifyS3UnknownException(
    "S3's list response repeats a continuation token from an earlier page.",
    "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 never sends " +
        "the same continuation token twice in one listing."
)
