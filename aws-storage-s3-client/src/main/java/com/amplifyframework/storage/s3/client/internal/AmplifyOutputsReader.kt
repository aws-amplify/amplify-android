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
package com.amplifyframework.storage.s3.client.internal

import android.content.Context
import android.content.res.Resources
import androidx.annotation.RawRes
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Reads the storage section of a Gen2 amplify_outputs.json with Swift's rules and texts (amplify-swift#4442), which
// name the file amplify_outputs.json, as Swift's do for its default resource. Checked against schema versions 1 to
// 1.5. Like V2, it ignores version's value: recheck if a later schema changes buckets.

private const val FILE = "amplify_outputs.json"
private const val DISTINCT_NAMES = "Give each entry in storage.buckets its own name (check any backend.addOutput " +
    "that adds buckets), or build an AmplifyS3ClientConfiguration in code."

internal fun readAmplifyOutputsResource(context: Context, @RawRes resourceId: Int): AmplifyS3ClientConfiguration {
    val bytes = try {
        context.resources.openRawResource(resourceId).use { it.readBytes() }
    } catch (error: Resources.NotFoundException) {
        throw AmplifyS3ConfigurationException(
            "$FILE was not found in the app's raw resources.",
            "Add $FILE to res/raw and pass its ID, such as R.raw.amplify_outputs.",
            RedactedCause(error)
        )
    } catch (error: IOException) {
        throw AmplifyS3ConfigurationException(
            "$FILE could not be read.",
            "Ensure the file is present and readable.",
            RedactedCause(error)
        )
    }
    // A new decoder refuses malformed UTF-8, which String(bytes) would replace; Swift's parser refuses it too.
    val json = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: CharacterCodingException) {
        throw outputsError("is not a valid JSON object", RedactedCause(error))
    }
    return readAmplifyOutputs(json)
}

internal fun readAmplifyOutputs(json: String): AmplifyS3ClientConfiguration {
    val document = try {
        Json.parseToJsonElement(json)
    } catch (error: SerializationException) {
        throw outputsError("is not a valid JSON object", RedactedCause(error))
    }
    val root = document as? JsonObject ?: throw outputsError("is not a valid JSON object")
    // A Gen1 file has top-level UserAgent and Version keys, and no Gen2 version.
    val gen2 = "version" in root
    if (!gen2 && ("UserAgent" in root || "Version" in root)) throw gen1Unsupported()
    val storage = when (val section = root["storage"]) {
        null, JsonNull -> throw AmplifyS3ConfigurationException(
            "$FILE has no \"storage\" section.",
            "Add storage to your backend and regenerate $FILE."
        )
        is JsonObject -> section
        else -> throw outputsError("has an invalid \"storage\" section")
    }
    // A file without version that nests storage under plugins is Gen1; a Gen2 file gets the missing-key error.
    if (!gen2 && storage["plugins"] is JsonObject && "aws_region" !in storage && "bucket_name" !in storage) {
        throw gen1Unsupported()
    }
    val region = storage.string("aws_region", at = "storage")
    val bucket = storage.string("bucket_name", at = "storage")
    val buckets = readBuckets(storage["buckets"])
    return AmplifyS3ClientConfiguration(region, bucket, buckets)
}

// Every entry of storage.buckets, keyed by name; other keys, such as paths, are ignored.
private fun readBuckets(section: JsonElement?): Map<String, S3BucketInfo> {
    if (section == null || section is JsonNull) return emptyMap()
    val entries = section as? JsonArray ?: throw outputsError("has an invalid \"storage.buckets\"")
    return buildMap {
        entries.forEachIndexed { index, entry ->
            val at = "storage.buckets[$index]"
            val bucket = entry as? JsonObject ?: throw outputsError("has an invalid \"$at\"")
            val name = bucket.string("name", at)
            val bucketName = bucket.string("bucket_name", at)
            val region = bucket.string("aws_region", at)
            val info = S3BucketInfo(bucketName, region)
            // An identical repeat is harmless; a different bucket under one name makes S3Bucket.fromOutputs ambiguous.
            if (getOrPut(name) { info } != info) {
                throw AmplifyS3ConfigurationException(
                    "$FILE has two buckets named \"$name\" in \"storage.buckets\".",
                    DISTINCT_NAMES
                )
            }
        }
    }
}

// The non-empty string at key, else an error naming the key by its path, never by its value.
private fun JsonObject.string(key: String, at: String): String {
    val path = "$at.$key"
    val value = this[key]
    if (value == null || value is JsonNull) throw outputsError("is missing \"$path\"")
    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw outputsError("has an invalid \"$path\"")
    if (text.isEmpty()) throw outputsError("has an empty \"$path\"")
    return text
}

private fun outputsError(problem: String, cause: Throwable? = null) =
    AmplifyS3ConfigurationException("$FILE $problem.", "Regenerate $FILE from your Amplify backend.", cause)

private fun gen1Unsupported() = AmplifyS3ConfigurationException(
    "$FILE (an amplifyconfiguration.json) is a Gen1 configuration, which AmplifyS3Client does not support.",
    "Use the Gen2 $FILE from your Amplify backend, or build an AmplifyS3ClientConfiguration in code."
)
