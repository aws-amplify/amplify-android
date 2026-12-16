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

import com.amplifyframework.storage.s3.client.internal.TransferId
import java.util.TreeMap

/**
 * Records kept in memory under [TransferStore]'s rules, as the SQLite store's statements apply them; the in-memory
 * store, and an SQLite store that runs memory-only, keep theirs in one. Not thread-safe: its store confines it.
 */
internal class TransferTable {
    private val records = HashMap<TransferId, TransferRecord>()
    private val parts = HashMap<TransferId, TreeMap<Int, PartRecord>>()
    private val tombstones = HashMap<TransferId, Long>()

    fun load(): List<StoredTransfer> = records.values
        .filterNot { it.isSettled }
        .sortedWith(LOAD_ORDER)
        .map { StoredTransfer(it, parts[it.id]?.values?.toList().orEmpty()) }

    fun upsert(record: TransferRecord): Boolean {
        val stored = records[record.id]
        if (stored != null) {
            if (record.revision <= stored.revision) return false
            if (stored.uploadId != record.uploadId) parts.remove(record.id)
        } else {
            val tombstone = tombstones[record.id]
            if (tombstone != null && record.revision <= tombstone) return false
            tombstones.remove(record.id)
        }
        records[record.id] = record
        return true
    }

    fun upsertPart(part: PartRecord, revision: Long): Boolean {
        val stored = records[part.transferId] ?: return false
        if (revision <= stored.revision) return false
        records[part.transferId] = stored.copy(revision = revision, updatedAtMs = part.updatedAtMs)
        parts.getOrPut(part.transferId) { TreeMap() }[part.number] = part
        return true
    }

    fun delete(id: TransferId): Long {
        val revision = (records[id]?.revision ?: tombstones[id] ?: 0) + 1
        records.remove(id)
        parts.remove(id)
        tombstones[id] = revision
        return revision
    }

    companion object {
        /** The load order: creation date, then sequence, then the ID's UTF-8, as SQLite's `BINARY` collation sorts. */
        val LOAD_ORDER: Comparator<TransferRecord> = compareBy<TransferRecord> { it.createdAtMs }
            .thenBy { it.sequence }
            .thenComparator { a, b -> compareByCodePoint(a.id.value, b.id.value) }

        /** Compares by code point, UTF-8's byte order; by UTF-16 code unit, U+E000-U+FFFF sort after U+10000. */
        fun compareByCodePoint(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val x = a.codePointAt(i)
                val y = b.codePointAt(j)
                if (x != y) return x.compareTo(y)
                i += Character.charCount(x)
                j += Character.charCount(y)
            }
            return (a.length - i).compareTo(b.length - j)
        }
    }
}
