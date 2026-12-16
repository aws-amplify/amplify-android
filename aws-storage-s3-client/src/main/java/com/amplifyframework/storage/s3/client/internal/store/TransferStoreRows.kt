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

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteStatement
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import java.io.File
import java.nio.charset.CharacterCodingException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A value the reader would refuse or read back changed, so the writer refuses it: no row is lost or altered later. */
internal class UnstorableValue(val column: String) : Exception("A $column value can't be stored.")

/** A stored value of the wrong type, missing, or one the writer never writes: its row can't be loaded. */
internal class UndecodableColumn(val column: String) : Exception("A $column value can't be read.")

/** A column the table lacks: a fault of its schema, not of one row's value, so the load fails and deletes nothing. */
internal class MissingColumn(val column: String) : Exception("No $column column.")

/** How records and parts are written to rows and read back; every name and format here is the schema's. */
internal object TransferStoreRows {
    /** The `parts` columns a load reads, after the row ID. */
    const val PART_COLUMNS = "transfer_id, number, size, etag, updated_at_ms"

    /** The largest part number S3 takes. */
    const val MAX_PART_NUMBER = 10_000

    /**
     * The record's columns in the schema's order, `id` first, as the values the statement binds.
     *
     * @throws UnstorableValue for a value the reader would refuse, or a text with an unpaired surrogate.
     */
    fun columns(record: TransferRecord): List<Pair<String, Any?>> {
        val (rangeFirst, rangeLast) = rangeColumns(record.range)
        return listOf(
            "id" to record.id.value,
            "revision" to record.revision,
            "sequence" to record.sequence,
            "kind" to record.kind.storedName,
            "status" to record.status.storedName,
            "delivered" to record.delivered,
            "object_key" to keyBytes(record.key),
            "created_at_ms" to record.createdAtMs,
            "updated_at_ms" to record.updatedAtMs,
            "content_type" to record.contentType,
            "metadata_json" to metadataJson(record.metadata),
            "sse_algorithm" to record.sse?.algorithm,
            "sse_kms_key_id" to record.sse?.kmsKeyId,
            "accelerate" to record.accelerate,
            "stall_timeout_ms" to stallTimeoutMs(record.stallTimeout),
            "local_path" to record.localPath?.path?.also { requireStorable(isStorablePath(it), "local_path") },
            "partial_name" to record.partialName?.also { requireStorable(isFileName(it), "partial_name") },
            "staged_name" to record.stagedName?.also { requireStorable(isFileName(it), "staged_name") },
            "source_size" to record.sourceSize?.also { requireStorable(it >= 0, "source_size") },
            "source_mtime_ns" to record.sourceMtimeNs,
            "source_ctime_ns" to record.sourceCtimeNs,
            "source_inode" to record.sourceInode,
            "source_dev" to record.sourceDevice,
            "range_first" to rangeFirst,
            "range_last" to rangeLast,
            "pinned_etag" to record.pinnedETag,
            "restarted" to record.restarted,
            "bytes_transferred" to record.bytesTransferred.also { requireStorable(it >= 0, "bytes_transferred") },
            "total_bytes" to record.totalBytes?.also { requireStorable(it >= 0, "total_bytes") },
            "upload_id" to record.uploadId,
            "part_size" to record.partSize?.also { requireStorable(it > 0, "part_size") },
            "result_etag" to record.resultETag,
            "result_version_id" to record.resultVersionId,
            "result_last_modified_ms" to record.resultLastModifiedMs,
            "result_size" to record.resultSize?.also { requireStorable(it >= 0, "result_size") },
            "result_content_type" to record.resultContentType,
            "result_metadata_json" to record.resultMetadata?.let(::metadataJson),
            "last_error_json" to record.lastError?.toJson(),
            "client_tag" to record.clientTag
        ).onEach { (column, value) -> if (value is String) requireStorable(value.isWellFormed(), column) }
    }

    /**
     * The record in [row], whose columns are named as the schema's.
     *
     * @throws UndecodableColumn for the first value it can't read.
     */
    fun record(row: RowReader): TransferRecord = TransferRecord(
        id = TransferId(row.text("id")),
        revision = row.long("revision"),
        sequence = row.long("sequence"),
        kind = StoredKind.of(row.text("kind")),
        status = StoredStatus.of(row.text("status")),
        key = row.utf8("object_key"),
        createdAtMs = row.long("created_at_ms"),
        updatedAtMs = row.long("updated_at_ms"),
        delivered = row.flag("delivered"),
        contentType = row.textOrNull("content_type"),
        metadata = metadata(row.text("metadata_json"), "metadata_json"),
        sse = sse(row),
        accelerate = row.flag("accelerate"),
        stallTimeout = stallTimeout(row.longOrNull("stall_timeout_ms")),
        localPath = row.textOrNull("local_path")?.let {
            if (isStorablePath(it)) File(it) else undecodable("local_path")
        },
        partialName = row.textOrNull("partial_name")?.also { if (!isFileName(it)) undecodable("partial_name") },
        stagedName = row.textOrNull("staged_name")?.also { if (!isFileName(it)) undecodable("staged_name") },
        sourceSize = row.nonNegativeOrNull("source_size"),
        sourceMtimeNs = row.longOrNull("source_mtime_ns"),
        sourceCtimeNs = row.longOrNull("source_ctime_ns"),
        sourceInode = row.longOrNull("source_inode"),
        sourceDevice = row.longOrNull("source_dev"),
        range = range(row.longOrNull("range_first"), row.longOrNull("range_last")),
        pinnedETag = row.textOrNull("pinned_etag"),
        restarted = row.flag("restarted"),
        bytesTransferred = row.nonNegativeOrNull("bytes_transferred") ?: undecodable("bytes_transferred"),
        totalBytes = row.nonNegativeOrNull("total_bytes"),
        uploadId = row.textOrNull("upload_id"),
        partSize = row.longOrNull("part_size")?.also { if (it <= 0) undecodable("part_size") },
        resultETag = row.textOrNull("result_etag"),
        resultVersionId = row.textOrNull("result_version_id"),
        resultLastModifiedMs = row.longOrNull("result_last_modified_ms"),
        resultSize = row.nonNegativeOrNull("result_size"),
        resultContentType = row.textOrNull("result_content_type"),
        resultMetadata = row.textOrNull("result_metadata_json")?.let { metadata(it, "result_metadata_json") },
        lastError = row.textOrNull("last_error_json")?.let {
            StoredError.fromJson(it) ?: undecodable("last_error_json")
        },
        clientTag = row.textOrNull("client_tag")
    )

    /** The part [part] is written as, in [PART_COLUMNS]' order. @throws UnstorableValue for an impossible part. */
    fun partColumns(part: PartRecord): List<Any?> {
        requireStorable(part.transferId.value.isWellFormed(), "transfer_id")
        requireStorable(part.number in 1..MAX_PART_NUMBER, "number")
        requireStorable(part.size >= 0, "size")
        requireStorable(part.eTag.isWellFormed(), "etag")
        return listOf(part.transferId.value, part.number, part.size, part.eTag, part.updatedAtMs)
    }

    /** The part in [row]. @throws UndecodableColumn for the first value it can't read. */
    fun part(row: RowReader): PartRecord = PartRecord(
        transferId = TransferId(row.text("transfer_id")),
        number = row.long("number").takeIf { it in 1..MAX_PART_NUMBER }?.toInt() ?: undecodable("number"),
        size = row.nonNegativeOrNull("size") ?: undecodable("size"),
        eTag = row.text("etag"),
        updatedAtMs = row.long("updated_at_ms")
    )

    // UTF-8, which keeps a NUL the key holds; a key with an unpaired surrogate has none, so it can't be kept.
    private fun keyBytes(key: String): ByteArray = try {
        key.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw UnstorableValue("object_key")
    }

    // A JSON object with sorted keys, which kotlinx's tree API prints in their order.
    private fun metadataJson(metadata: Map<String, String>): String =
        JsonObject(metadata.toSortedMap().mapValues { JsonPrimitive(it.value) }).toString()

    private fun metadata(json: String, column: String): Map<String, String> {
        val fields = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: undecodable(column)
        return fields.mapValues { (_, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: undecodable(column)
        }
    }

    private fun sse(row: RowReader): StoredSse? {
        val algorithm = row.textOrNull("sse_algorithm")
        val keyId = row.textOrNull("sse_kms_key_id")
        return when {
            algorithm != null -> StoredSse(algorithm, keyId)
            keyId != null -> undecodable("sse_kms_key_id")
            else -> null
        }
    }

    // 0 is disabled; an interval is kept in whole milliseconds, rounded up, so a positive one never reads as 0.
    private fun stallTimeoutMs(timeout: S3StallTimeout?): Long? = when (timeout) {
        null -> null
        S3StallTimeout.Disabled -> 0
        is S3StallTimeout.Interval -> {
            val duration = timeout.duration
            requireStorable(duration.isPositive() && duration.isFinite(), "stall_timeout_ms")
            val whole = duration.inWholeMilliseconds
            if (duration > whole.milliseconds) whole + 1 else whole
        }
    }

    private fun stallTimeout(ms: Long?): S3StallTimeout? = when {
        ms == null -> null
        ms == 0L -> S3StallTimeout.Disabled
        ms > 0 -> S3StallTimeout.Interval(ms.milliseconds)
        else -> undecodable("stall_timeout_ms")
    }

    // A null last with a first is From(first); the writer checks the range as a download's validation does.
    private fun rangeColumns(range: S3ByteRange?): Pair<Long?, Long?> = when (range) {
        null -> null to null
        is S3ByteRange.From -> range.first.also { requireStorable(it >= 0, "range_first") } to null
        is S3ByteRange.Closed -> {
            requireStorable(range.first >= 0, "range_first")
            requireStorable(range.last >= range.first, "range_last")
            range.first to range.last
        }
    }

    private fun range(first: Long?, last: Long?): S3ByteRange? = when {
        first == null && last == null -> null
        first == null || first < 0 -> undecodable("range_first")
        last == null -> S3ByteRange.From(first)
        last < first -> undecodable("range_last")
        else -> S3ByteRange.Closed(first, last)
    }

    // An absolute path; a NUL can't be in a file name.
    private fun isStorablePath(path: String): Boolean = File(path).isAbsolute && '\u0000' !in path

    // One plain name in its directory, so nothing named in a record can point outside it.
    private fun isFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

    // No unpaired surrogate: SQLite's UTF-8 merges one with the next character, which changes the text or its JSON.
    private fun String.isWellFormed(): Boolean {
        var i = 0
        while (i < length) {
            val c = this[i]
            i += when {
                c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate() -> 2
                c.isSurrogate() -> return false
                else -> 1
            }
        }
        return true
    }

    private fun requireStorable(valid: Boolean, column: String) {
        if (!valid) throw UnstorableValue(column)
    }

    private fun undecodable(column: String): Nothing = throw UndecodableColumn(column)
}

/** One row's values by column name, each read only as the type the schema gives it. */
internal class RowReader(private val statement: SQLiteStatement) {
    private val indexes: Map<String, Int> = statement.getColumnNames().withIndex().associate { it.value to it.index }

    fun longOrNull(column: String): Long? = when (type(column)) {
        SQLITE_DATA_NULL -> null
        SQLITE_DATA_INTEGER -> statement.getLong(index(column))
        else -> throw UndecodableColumn(column)
    }

    fun long(column: String): Long = longOrNull(column) ?: throw UndecodableColumn(column)

    fun nonNegativeOrNull(column: String): Long? = longOrNull(column)?.also {
        if (it < 0) throw UndecodableColumn(column)
    }

    fun flag(column: String): Boolean = long(column) != 0L

    fun textOrNull(column: String): String? = when (type(column)) {
        SQLITE_DATA_NULL -> null
        SQLITE_DATA_TEXT -> statement.getText(index(column))
        else -> throw UndecodableColumn(column)
    }

    fun text(column: String): String = textOrNull(column) ?: throw UndecodableColumn(column)

    /** A BLOB of UTF-8, as the writer stores keys, or TEXT; invalid UTF-8 is refused, never replaced. */
    fun utf8(column: String): String = when (type(column)) {
        // getBlob, as the cell's first read, gives a TEXT cell's stored UTF-8 too, where getText would replace.
        SQLITE_DATA_BLOB, SQLITE_DATA_TEXT -> try {
            statement.getBlob(index(column)).decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw UndecodableColumn(column)
        }
        else -> throw UndecodableColumn(column)
    }

    private fun type(column: String): Int = statement.getColumnType(index(column))

    private fun index(column: String): Int = indexes[column] ?: throw MissingColumn(column)
}
