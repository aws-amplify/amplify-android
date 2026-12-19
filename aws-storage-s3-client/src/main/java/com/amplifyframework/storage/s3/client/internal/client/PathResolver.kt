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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/**
 * Resolves one operation's paths to object keys or key prefixes; make one per operation, and use it from one coroutine
 * at a time. It keeps the identity ID provider's first non-empty answer, so the operation's `fromIdentityId` paths
 * share one ID.
 */
internal class PathResolver(private val identityIdProvider: IdentityIdProvider?) {
    // Not kept after a failed call, or an empty or null answer, so the next path asks again.
    private var identityId: String? = null

    /**
     * [path]'s object key: its string exactly as given, never trimmed, or what its function builds from the identity
     * ID, checked by [validateKey]. Only the provider's call checks for a cancel.
     *
     * @throws AmplifyS3ConfigurationException for a `fromIdentityId` path when the client has no identity ID provider.
     * @throws AmplifyS3CredentialsException when the provider throws an exception, even its own
     *   `CancellationException` while the caller is active, with what it threw as the cause; or when it returns an
     *   empty identity ID, or null.
     * @throws AmplifyS3ValidationException when the path's function throws an exception or returns null, or for a key
     *   [validateKey] refuses.
     * @throws CancellationException when the caller is cancelled before the provider is asked, or by the time it fails.
     */
    suspend fun key(path: S3Path): String {
        val key = resolve(path)
        validateKey(key)
        return key
    }

    /**
     * [path]'s key prefix, for list and listAll: resolved as [key] resolves a key, and checked by [validatePrefix],
     * which allows "." and ".." segments; it throws what [key] throws, for a prefix [validatePrefix] refuses.
     */
    suspend fun prefix(path: S3Path): String {
        val prefix = resolve(path)
        validatePrefix(prefix)
        return prefix
    }

    private suspend fun resolve(path: S3Path): String = when (val source = path.source) {
        is S3Path.Source.Literal -> source.path
        is S3Path.Source.IdentityBased -> build(source.resolver, identityId())
    }

    private suspend fun identityId(): String {
        identityId?.let { return it }
        val provider = identityIdProvider ?: throw noIdentityIdProvider()
        currentCoroutineContext().ensureActive()
        // Nullable, since Java code can return null.
        val answer: String? = try {
            provider.getIdentityId()
        } catch (e: Exception) {
            // As in perform: once the caller is cancelled, a failure is the cancellation.
            val context = currentCoroutineContext()
            if (!context.isActive) {
                if (e is CancellationException) throw e
                context.ensureActive()
            }
            throw AmplifyS3CredentialsException(
                "The identity ID provider could not provide an identity ID.",
                "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw.",
                e
            )
        }
        if (answer.isNullOrEmpty()) {
            // A failure too, so not kept; once the caller is cancelled, the cancellation.
            currentCoroutineContext().ensureActive()
            throw AmplifyS3CredentialsException(
                if (answer == null) {
                    "The identity ID provider returned null."
                } else {
                    "The identity ID provider returned an empty identity ID."
                },
                "Check the identityIdProvider passed to AmplifyS3Client; it must return the current identity's ID."
            )
        }
        identityId = answer
        return answer
    }

    // The app's function, typed to return null as Java code can; a throw's cause is redacted, since what it throws can
    // name the identity ID or the key.
    private fun build(function: (identityId: String) -> String?, identityId: String): String {
        val built = try {
            function(identityId)
        } catch (e: Exception) {
            throw AmplifyS3ValidationException(
                "The function passed to S3Path.fromIdentityId threw an exception.",
                "Check the function passed to S3Path.fromIdentityId; the cause has the class and stack trace of what " +
                    "it threw.",
                RedactedCause(e)
            )
        }
        return built ?: throw AmplifyS3ValidationException(
            "The function passed to S3Path.fromIdentityId returned null.",
            "Check the function passed to S3Path.fromIdentityId; it must return the object's key."
        )
    }

    companion object {
        /** S3's limit on a key's length, in UTF-8 bytes. */
        const val MAXIMUM_KEY_BYTES = 1_024

        /**
         * What [key] would throw for [path] without asking [identityIdProvider], as Swift's `keyFailure(of:)`: a
         * `fromString` key [validateKey] refuses, or a `fromIdentityId` path with no provider; null for any other.
         */
        fun keyFailure(path: S3Path, identityIdProvider: IdentityIdProvider?): AmplifyS3Exception? =
            when (val source = path.source) {
                is S3Path.Source.Literal -> try {
                    validateKey(source.path)
                    null
                } catch (e: AmplifyS3ValidationException) {
                    e
                }
                is S3Path.Source.IdentityBased -> if (identityIdProvider == null) noIdentityIdProvider() else null
            }

        private fun noIdentityIdProvider() = AmplifyS3ConfigurationException(
            "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
            "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
        )

        /**
         * Checks [key] in order: not empty, no leading "/", no unpaired UTF-16 surrogate, at most [MAXIMUM_KEY_BYTES]
         * in UTF-8, and no "." or ".." segment; nothing is trimmed.
         *
         * @throws AmplifyS3ValidationException for the first check it fails, with a text that never holds the key.
         */
        fun validateKey(key: String) {
            checkPath(key, ifEmpty = "Pass the object's key, such as \"public/photo.jpg\".")
            // OkHttp resolves these in a URL's path, which S3 signs as it is; one rule for every key, wherever it goes.
            key.split('/').firstOrNull { it == "." || it == ".." }?.let { segment ->
                throw invalid(
                    "The path has a \"$segment\" segment.",
                    "Remove the \".\" and \"..\" segments from the path: this client refuses them in every key, " +
                        "since the HTTP client would resolve them in a URL's path."
                )
            }
        }

        /**
         * Checks [prefix] as [validateKey] checks a key, with a suggestion of its own for an empty one, but allows "."
         * and ".." segments: a prefix goes in the query, which OkHttp never resolves, and "photos/." lists
         * "photos/.hidden".
         *
         * @throws AmplifyS3ValidationException for the first check it fails, with a text that never holds the prefix.
         */
        fun validatePrefix(prefix: String) = checkPath(
            prefix,
            ifEmpty = "Pass a key prefix, such as \"public/\". To list the whole bucket, use s3Client."
        )

        // The checks keys and prefixes share, in order; [ifEmpty] is the suggestion for an empty one.
        private fun checkPath(path: String, ifEmpty: String) {
            if (path.isEmpty()) throw invalid("The path is empty.", ifEmpty)
            if (path.startsWith('/')) {
                throw invalid(
                    "The path starts with \"/\".",
                    "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                        "different keys."
                )
            }
            // The bytes the SDK sends, so the length S3 counts; strict, as it sends an unpaired surrogate as "?".
            val bytes = try {
                path.encodeToByteArray(throwOnInvalidSequence = true).size
            } catch (e: CharacterCodingException) {
                throw invalid(
                    "The path has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
                    "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK would " +
                        "send it as \"?\", so the request would name another key."
                )
            }
            if (bytes > MAXIMUM_KEY_BYTES) {
                throw invalid(
                    "The path is $bytes bytes long in UTF-8; S3 keys are at most $MAXIMUM_KEY_BYTES bytes.",
                    "Use a shorter path."
                )
            }
        }

        private fun invalid(message: String, recoverySuggestion: String) =
            AmplifyS3ValidationException(message, recoverySuggestion)
    }
}

/** A resolver for one operation's paths, with this client's identity ID provider. */
internal fun ServiceContext.pathResolver(): PathResolver = PathResolver(identityIdProvider)
