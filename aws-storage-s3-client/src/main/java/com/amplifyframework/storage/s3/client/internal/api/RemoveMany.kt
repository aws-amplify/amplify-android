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

import aws.sdk.kotlin.services.s3.deleteObjects
import aws.sdk.kotlin.services.s3.model.Delete
import aws.sdk.kotlin.services.s3.model.ObjectIdentifier
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3RemoveManyOptions
import com.amplifyframework.storage.s3.client.S3RemoveManyResult
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * removeMany's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the bucket, then each path
 * and its XML 1.0 check in input order, with one identity ID for the call, so an invalid one sends nothing; then one
 * DeleteObjects per [MAX_KEYS_PER_REQUEST] keys, in order, never accelerated (D33), with D30's result.
 */
internal suspend fun AmplifyS3Client.removeManyShell(
    paths: List<S3Path>,
    options: S3RemoveManyOptions
): Result<S3RemoveManyResult, AmplifyS3Exception> = core.request {
    val scope = core.context.buckets.scope(options.bucket, accelerate = false)
    // One resolver for every path, so the identity ID provider is asked at most once.
    val resolver = core.context.pathResolver()
    val keys = paths.map { path -> resolver.key(path).also(::checkXmlCharacters) }
    core.removeInBatches(scope, keys)
}

/** The most keys one DeleteObjects takes. */
private const val MAX_KEYS_PER_REQUEST = 1_000

/**
 * Removes [keys], duplicates included, in batches of [MAX_KEYS_PER_REQUEST] in order, checking for a cancel first and
 * before each. The first batch's failure is thrown, since no outcome is known; a later one's keys become failures
 * with its S3 code alone, and the keys after it are left unsent (D30).
 */
private suspend fun ClientCore.removeInBatches(scope: ScopeKey, keys: List<String>): S3RemoveManyResult {
    // An empty list sends nothing, but a cancelled caller still gets its CancellationException.
    currentCoroutineContext().ensureActive()
    val removedItems = mutableListOf<S3Item>()
    val failures = mutableListOf<S3RemoveManyResult.Failure>()
    val batches = keys.chunked(MAX_KEYS_PER_REQUEST)
    for ((index, batch) in batches.withIndex()) {
        // A cancelled caller sends no further batch; perform's withContext checks too, but the rule belongs here.
        currentCoroutineContext().ensureActive()
        val reported = try {
            removeBatch(scope, batch)
        } catch (e: AmplifyS3Exception) {
            // S3 may still have removed some of the first batch's keys; the error says nothing about which.
            if (index == 0) throw e
            // No message: S3's for the whole request can name the principal and other keys, and D25 never renders it.
            failures += batch.map { key -> S3RemoveManyResult.Failure(key, e.s3ErrorCode, null, null) }
            return S3RemoveManyResult(removedItems, failures, unsentPaths = batches.drop(index + 1).flatten())
        }
        removedItems += reported.removedItems
        failures += reported.failures
    }
    return S3RemoveManyResult(removedItems, failures)
}

/**
 * One DeleteObjects for [keys] through [scope]'s regional client, with only the bucket, the keys and `Quiet` false, so
 * S3 lists the keys it removed as well as those it didn't; the SDK adds the CRC32 checksum S3 requires.
 *
 * @throws AmplifyS3Exception what [ClientCore.perform] throws, and [AmplifyS3UnknownException] for an entry without a
 *   key or with an empty one.
 */
private suspend fun ClientCore.removeBatch(scope: ScopeKey, keys: List<String>): S3RemoveManyResult {
    val response = perform(S3Action.REMOVE_MANY) {
        context.buckets.client(scope, accelerate = false).deleteObjects {
            bucket = scope.bucket
            delete = Delete {
                objects = keys.map { sent -> ObjectIdentifier { key = sent } }
                quiet = false
            }
        }
    }
    val sent = SentKeys(keys)
    return S3RemoveManyResult(
        // S3 sets VersionId only for a version the request names, and none is named, so the marker's ID is the one.
        removedItems = response.deleted.orEmpty().map { deleted ->
            S3Item(path = sent.keyFor(deleted.key), versionId = deleted.deleteMarkerVersionId)
        },
        failures = response.errors.orEmpty().map { error ->
            S3RemoveManyResult.Failure(sent.keyFor(error.key), error.code, error.message, error.versionId)
        }
    )
}

/**
 * Maps S3's echo of a key to the key as sent: a sent key is itself; else the one sent key whose form, each CR or CRLF
 * read as an LF as XML's line-end rule reads a raw one, is the echo's, as in Swift; else, as for a form two sent keys
 * share, the echo as S3 sent it. The SDK's parser keeps a raw CR, so the form is the fallback.
 */
private class SentKeys(keys: List<String>) {
    private val exact = keys.toHashSet()

    // Each sent key with a CR, by its form; null for a form two of them share. A key without a CR is its own form.
    private val byForm = HashMap<String, String?>().apply {
        keys.filter { '\r' in it }.forEach { key ->
            val form = key.withLineEndsAsLf()
            this[form] = if (containsKey(form) && this[form] != key) null else key
        }
    }

    /**
     * The sent key that [echo] names, or [echo] if none matches.
     *
     * @throws AmplifyS3UnknownException for an entry without a key or with an empty one, which no sent key is.
     */
    fun keyFor(echo: String?): String {
        val key = echo?.ifEmpty { null } ?: throw AmplifyS3UnknownException(
            "S3's delete response has an entry without a key.",
            "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 " +
                "sends the key of every object it reports."
        )
        if (key in exact) return key
        return byForm[key.withLineEndsAsLf()] ?: key
    }

    private fun String.withLineEndsAsLf() = replace("\r\n", "\n").replace('\r', '\n')
}

/**
 * Refuses a key with a character that XML 1.0 can't carry, which the SDK would still write: a C0 control character
 * (U+0000-U+001F) other than tab, LF and CR as a character reference XML 1.0 forbids, such as "&#x1;", and U+FFFE or
 * U+FFFF as it is. The text names the code point, never the key.
 *
 * @throws AmplifyS3ValidationException for the first such character.
 */
private fun checkXmlCharacters(key: String) {
    var index = 0
    while (index < key.length) {
        val codePoint = key.codePointAt(index)
        if (!codePoint.isXmlCharacter()) {
            val name = "U+" + codePoint.toString(HEX).uppercase().padStart(MIN_CODE_POINT_DIGITS, '0')
            throw AmplifyS3ValidationException(
                "A path has the character $name, which XML 1.0 can't carry, and removeMany sends its paths to S3 as " +
                    "XML.",
                "Remove that object with AmplifyS3Client.remove, which sends its key in the URL."
            )
        }
        index += Character.charCount(codePoint)
    }
}

// XML 1.0's Char production; a lone surrogate isn't one, though PathResolver has refused it already.
private fun Int.isXmlCharacter(): Boolean = this == TAB ||
    this == LF ||
    this == CR ||
    this in 0x20..0xD7FF ||
    this in 0xE000..0xFFFD ||
    this in 0x10000..0x10FFFF

private const val TAB = 0x9
private const val LF = 0xA
private const val CR = 0xD
private const val HEX = 16
private const val MIN_CODE_POINT_DIGITS = 4
