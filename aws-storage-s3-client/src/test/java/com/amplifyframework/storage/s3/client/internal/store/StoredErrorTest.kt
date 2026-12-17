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
package com.amplifyframework.storage.s3.client.internal.store

import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException
import org.junit.Test

/** How the store keeps a failed transfer's error (D25 (4)); Swift's StoredErrorTests, ported. */
class StoredErrorTest {
    @Test
    fun `every subtype comes back with its texts and no cause`() {
        // Given: an error of each subtype, two with a cause
        val errors: List<AmplifyS3Exception> = listOf(
            AmplifyS3AccessDeniedException("access denied text", "access denied fix"),
            AmplifyS3CredentialsException("credentials text", "credentials fix", IllegalStateException("Expired.")),
            AmplifyS3NotFoundException("not found text", "not found fix"),
            AmplifyS3ServiceException("service text", "service fix"),
            AmplifyS3ValidationException("validation text", "validation fix"),
            AmplifyS3LocalFileException("local file text", "local file fix"),
            AmplifyS3TransferException("transfer text", "transfer fix", RedactedCause(IOException("Gone."))),
            AmplifyS3CancelledException("cancelled text", "cancelled fix"),
            AmplifyS3ConfigurationException("configuration text", "configuration fix"),
            AmplifyS3UnknownException("unknown text", "unknown fix")
        )

        // When
        val rebuilt = errors.map { StoredError.fromJson(StoredError.of(it).toJson())!!.toException() }

        // Then: each is its subtype again, with its texts and nothing underneath
        rebuilt.zip(errors).forEach { (copy, original) ->
            withClue(original::class.simpleName) {
                copy::class shouldBe original::class
                copy.message shouldBe original.message
                copy.recoverySuggestion shouldBe original.recoverySuggestion
                copy.cause.shouldBeNull()
            }
        }
        errors.map { StoredError.of(it).case } shouldBe listOf(
            "access_denied",
            "credentials",
            "not_found",
            "service",
            "validation",
            "local_file",
            "transfer",
            "cancelled",
            "configuration",
            "unknown"
        )
    }

    @Test
    fun `a provider's error is kept without the clause that points at its cause, which comes back without one`() {
        // Given: the credentials provider's error, as the mapper makes it, and the identity ID provider's, as the path
        // resolver does, each with what the provider threw as its cause
        val credentials = S3ErrorMapper.credentials(IllegalStateException("Signed out."))
        val identity = AmplifyS3CredentialsException(
            "The identity ID provider could not provide an identity ID.",
            "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw.",
            IllegalStateException("Signed out.")
        )

        // When: each is stored and restored, as a failed transfer's is after a relaunch
        val restored = listOf(credentials, identity).map {
            StoredError.fromJson(StoredError.of(it).toJson())!!.toException()
        }

        // Then: the live errors keep their suggestions; the restored ones, which have no cause, don't point at one
        credentials.recoverySuggestion shouldBe
            "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
        restored.map { it.recoverySuggestion } shouldBe listOf(
            "Check the credentials provider passed to AmplifyS3Client.",
            "Check the identityIdProvider passed to AmplifyS3Client."
        )
        restored.forEach {
            it.shouldBeInstanceOf<AmplifyS3CredentialsException>()
            it.cause.shouldBeNull()
        }
    }

    @Test
    fun `S3's status and code come back for the subtypes that carry them`() {
        // Given: the three response subtypes with S3's status and code, or only a status, and a subtype without them
        val notFound = AmplifyS3NotFoundException("No key.", "Check it.", statusCode = 404, s3ErrorCode = "NoSuchKey")
        val denied = AmplifyS3AccessDeniedException("Denied.", "Ask.", statusCode = 403, s3ErrorCode = "AccessDenied")
        val busy = AmplifyS3ServiceException("Busy.", "Retry.", statusCode = 503)
        val stalled = AmplifyS3TransferException("Stalled.", "Retry.")

        // When
        val copies = listOf(notFound, denied, busy, stalled).map { StoredError.of(it).toException() }

        // Then
        copies.map { it.statusCode } shouldBe listOf(404, 403, 503, null)
        copies.map { it.s3ErrorCode } shouldBe listOf("NoSuchKey", "AccessDenied", null, null)
        StoredError.of(stalled).status.shouldBeNull()
    }

    @Test
    fun `the JSON has fixed, sorted keys, leaves out a missing status or code, and never holds the cause`() {
        // Given: an error with S3's status and code, and one with a cause whose message names a key
        val busy = AmplifyS3ServiceException("S3 is busy.", "Retry later.", statusCode = 503, s3ErrorCode = "SlowDown")
        val credentials = AmplifyS3CredentialsException(
            "The credentials provider failed.",
            "Check the provider.",
            IllegalStateException("No session for private/us-east-1:abcd/photo.jpg")
        )

        // When
        val busyJson = StoredError.of(busy).toJson()
        val credentialsJson = StoredError.of(credentials).toJson()

        // Then
        busyJson shouldBe "{\"case\":\"service\",\"code\":\"SlowDown\",\"description\":\"S3 is busy.\"," +
            "\"status\":503,\"suggestion\":\"Retry later.\"}"
        credentialsJson shouldBe "{\"case\":\"credentials\",\"description\":\"The credentials provider failed.\"," +
            "\"suggestion\":\"Check the provider.\"}"
        credentialsJson shouldNotContain "photo.jpg"
    }

    @Test
    fun `a case this version doesn't know comes back as an unknown error with its texts`() {
        // Given: an error a later version stored, of a case this one doesn't have
        val json = "{\"case\":\"network\",\"description\":\"Offline.\",\"suggestion\":\"Reconnect.\",\"status\":0}"

        // When
        val error = StoredError.fromJson(json)!!.toException()

        // Then
        error.shouldBeInstanceOf<AmplifyS3UnknownException>()
        error.message shouldBe "Offline."
        error.recoverySuggestion shouldBe "Reconnect."
        error.statusCode.shouldBeNull()
    }

    @Test
    fun `JSON without a string case, description and suggestion can't be read, and other keys are ignored`() {
        // Given / When / Then: what is read, and what isn't
        val texts = "\"description\":\"d\",\"suggestion\":\"s\""
        StoredError.fromJson("{\"case\":\"service\",$texts,\"extra\":[1],\"status\":null,\"code\":null}") shouldBe
            StoredError("service", "d", "s")
        listOf(
            "",
            "not json",
            "[]",
            "\"service\"",
            "{\"case\":\"service\",\"description\":\"d\"}",
            "{\"case\":1,$texts}",
            "{\"case\":null,$texts}",
            "{\"case\":\"service\",$texts,\"status\":\"503\"}",
            "{\"case\":\"service\",$texts,\"status\":5.5}",
            "{\"case\":\"service\",$texts,\"code\":42}",
            "{\"case\":\"service\",$texts,\"code\":{}}"
        ).forEach { json -> withClue(json) { StoredError.fromJson(json).shouldBeNull() } }
    }
}
