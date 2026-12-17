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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.deleteObject
import aws.sdk.kotlin.services.s3.deleteObjects
import aws.sdk.kotlin.services.s3.listObjectsV2
import aws.sdk.kotlin.services.s3.model.Delete
import aws.sdk.kotlin.services.s3.model.ObjectIdentifier
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A key prefix that one test owns, `public/s3-client-integ/<UUID>/`, in the area guests can reach. V2's suites share
 * the bucket and run at the same time, so a test writes, lists and removes only under its own prefix; outside it, it
 * may only read, or try to remove, a random key where nothing can be stored and the guest may not delete.
 */
internal class TestPrefix private constructor(
    /** The prefix, ending in "/". */
    val value: String
) {
    /** The key [name] under this prefix. */
    fun key(name: String): String = value + name

    /**
     * Runs [block], then [cleanUp] with [deleteAlone], and returns the block's result. After a failed block, in a
     * cancelled or timed-out test too, the cleanup still runs, within [CLEANUP_TIMEOUT] of real time, and its own
     * failure is added to the block's error as suppressed rather than replacing it.
     */
    suspend fun <T> cleaningUp(
        s3Client: S3Client,
        bucket: String,
        deleteAlone: Collection<String> = emptyList(),
        block: suspend () -> T
    ): T {
        val result = try {
            block()
        } catch (error: Throwable) {
            try {
                // NonCancellable, so a cancelled test still cleans up; Default, so the bound is real time in runTest.
                withContext(NonCancellable + Dispatchers.Default) {
                    withTimeout(CLEANUP_TIMEOUT) { cleanUp(s3Client, bucket, deleteAlone) }
                }
            } catch (cleanupError: Throwable) {
                // Back in a cancelled test, withContext throws the test's own exception, which can't suppress itself.
                if (cleanupError !== error) error.addSuppressed(cleanupError)
            }
            throw error
        }
        cleanUp(s3Client, bucket, deleteAlone)
        return result
    }

    /**
     * Deletes each of [deleteAlone], keys under this prefix that a DeleteObjects body can't carry, with its own
     * DeleteObject, then every other object S3 lists under this prefix with [s3Client], up to 1,000 keys per
     * DeleteObjects, and returns their keys; a key outside the prefix is never sent. Fails if S3 refuses to delete any.
     */
    suspend fun cleanUp(
        s3Client: S3Client,
        bucket: String,
        deleteAlone: Collection<String> = emptyList()
    ): List<String> {
        require(deleteAlone.all { it.startsWith(value) }) { "A key to delete alone is outside $value." }
        // A DeleteObject sends its key in the path, which can carry what an XML body can't, such as U+0001.
        deleteAlone.forEach { key ->
            s3Client.deleteObject {
                this.bucket = bucket
                this.key = key
            }
        }
        val deleted = deleteAlone.toMutableList()
        var token: String? = null
        do {
            val page = s3Client.listObjectsV2 {
                this.bucket = bucket
                prefix = value
                continuationToken = token
            }
            val keys = page.contents.orEmpty().mapNotNull { it.key }
                .filter { it.startsWith(value) && it !in deleteAlone }
            if (keys.isNotEmpty()) {
                val refused = s3Client.deleteObjects {
                    this.bucket = bucket
                    delete = Delete {
                        objects = keys.map { ObjectIdentifier { key = it } }
                        quiet = true
                    }
                }.errors.orEmpty()
                if (refused.isNotEmpty()) {
                    val codes = refused.mapNotNull { it.code }.distinct()
                    throw AssertionError(
                        "S3 refused to delete ${refused.size} of ${keys.size} objects under $value: $codes"
                    )
                }
                deleted += keys
            }
            // The next page only while S3 says there is one and sends its token.
            token = page.nextContinuationToken.takeIf { page.isTruncated == true }
        } while (token != null)
        return deleted
    }

    override fun toString(): String = value

    companion object {
        /** The real-time bound on the cleanup after a failed block. */
        val CLEANUP_TIMEOUT: Duration = 30.seconds

        // The parent of every test prefix; the lifecycle rule that infra/README.md asks for expires what's left in it.
        private const val ROOT = "public/s3-client-integ/"

        /** A new prefix, which no other test or run uses. */
        fun create(): TestPrefix = TestPrefix("$ROOT${UUID.randomUUID()}/")
    }
}
