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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * An [AmplifyS3Exception] as the store keeps it: its subtype as [case], its texts, and S3's [status] and [code];
 * never its cause (D25 (4)). Its texts are the error's own, which name no key, path or S3 message, less a suggestion's
 * pointer to the cause it doesn't keep.
 */
internal data class StoredError(
    val case: String,
    val description: String,
    val suggestion: String,
    val status: Int? = null,
    val code: String? = null
) {
    /** The error again, without a cause; an unknown [case] is [AmplifyS3UnknownException]. */
    fun toException(): AmplifyS3Exception = when (case) {
        ACCESS_DENIED -> AmplifyS3AccessDeniedException(
            description,
            suggestion,
            statusCode = status,
            s3ErrorCode = code
        )
        CREDENTIALS -> AmplifyS3CredentialsException(description, suggestion)
        NOT_FOUND -> AmplifyS3NotFoundException(description, suggestion, statusCode = status, s3ErrorCode = code)
        SERVICE -> AmplifyS3ServiceException(description, suggestion, statusCode = status, s3ErrorCode = code)
        VALIDATION -> AmplifyS3ValidationException(description, suggestion)
        LOCAL_FILE -> AmplifyS3LocalFileException(description, suggestion)
        TRANSFER -> AmplifyS3TransferException(description, suggestion)
        CANCELLED -> AmplifyS3CancelledException(description, suggestion)
        CONFIGURATION -> AmplifyS3ConfigurationException(description, suggestion)
        else -> AmplifyS3UnknownException(description, suggestion)
    }

    /** The JSON the store writes: these keys, sorted, never change; a missing status or code is left out. */
    fun toJson(): String = buildJsonObject {
        put(KEY_CASE, case)
        code?.let { put(KEY_CODE, it) }
        put(KEY_DESCRIPTION, description)
        status?.let { put(KEY_STATUS, it) }
        put(KEY_SUGGESTION, suggestion)
    }.toString()

    companion object {
        const val ACCESS_DENIED = "access_denied"
        const val CREDENTIALS = "credentials"
        const val NOT_FOUND = "not_found"
        const val SERVICE = "service"
        const val VALIDATION = "validation"
        const val LOCAL_FILE = "local_file"
        const val TRANSFER = "transfer"
        const val CANCELLED = "cancelled"
        const val CONFIGURATION = "configuration"
        const val UNKNOWN = "unknown"

        private const val KEY_CASE = "case"
        private const val KEY_CODE = "code"
        private const val KEY_DESCRIPTION = "description"
        private const val KEY_STATUS = "status"
        private const val KEY_SUGGESTION = "suggestion"

        // The provider errors' closing clause, which sends the reader to a cause that a restored error doesn't have.
        private const val CAUSE_CLAUSE = "; the cause is the error it threw."

        /** [error] as the store keeps it: a suggestion that ends by pointing at the cause ends without that clause. */
        fun of(error: AmplifyS3Exception) = StoredError(
            case = when (error) {
                is AmplifyS3AccessDeniedException -> ACCESS_DENIED
                is AmplifyS3CredentialsException -> CREDENTIALS
                is AmplifyS3NotFoundException -> NOT_FOUND
                is AmplifyS3ServiceException -> SERVICE
                is AmplifyS3ValidationException -> VALIDATION
                is AmplifyS3LocalFileException -> LOCAL_FILE
                is AmplifyS3TransferException -> TRANSFER
                is AmplifyS3CancelledException -> CANCELLED
                is AmplifyS3ConfigurationException -> CONFIGURATION
                is AmplifyS3UnknownException -> UNKNOWN
            },
            description = error.message.orEmpty(),
            suggestion = withoutCauseClause(error.recoverySuggestion),
            status = error.statusCode,
            code = error.s3ErrorCode
        )

        private fun withoutCauseClause(suggestion: String) =
            if (suggestion.endsWith(CAUSE_CLAUSE)) suggestion.removeSuffix(CAUSE_CLAUSE) + "." else suggestion

        /**
         * The error [json] holds; null unless it is an object with a string case, description and suggestion, and an
         * integer status and string code where they aren't missing or null. Other keys are ignored.
         */
        fun fromJson(json: String): StoredError? {
            val element = try {
                Json.parseToJsonElement(json)
            } catch (_: IllegalArgumentException) {
                // SerializationException, which the parser throws, is one.
                return null
            }
            val fields = element as? JsonObject ?: return null
            fun text(key: String): String? = (fields[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val status = when (val value = fields[KEY_STATUS]) {
                null, JsonNull -> null
                is JsonPrimitive -> value.takeIf { !it.isString }?.intOrNull ?: return null
                else -> return null
            }
            val code = when (fields[KEY_CODE]) {
                null, JsonNull -> null
                else -> text(KEY_CODE) ?: return null
            }
            return StoredError(
                case = text(KEY_CASE) ?: return null,
                description = text(KEY_DESCRIPTION) ?: return null,
                suggestion = text(KEY_SUGGESTION) ?: return null,
                status = status,
                code = code
            )
        }
    }
}
