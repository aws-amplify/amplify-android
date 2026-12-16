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

import androidx.sqlite.SQLiteConnection
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.text.Normalizer

/** Takes a store from one version to the next; runs inside the open's transaction, with foreign keys off. */
internal fun interface Migration {
    fun migrate(connection: SQLiteConnection)
}

/** A file SQLite reads but no store could have written, or one that fails its check: the open sets it aside. */
internal class DamagedStore(val detail: String) : Exception("The transfer store is damaged: $detail.")

/** The store's schema, its migrations and its `meta` row; `PRAGMA user_version` is the store's version. */
internal object TransferStoreSchema {
    /** One migration per version: the one at index `n` takes a store from version `n` to `n + 1`. */
    val migrations: List<Migration> = listOf(Migration(::createVersion1))

    /** What [prepare] decided. */
    sealed interface Prepared {
        /** The store is at the migrations' version, and its `meta` row names the scope. */
        data object Ready : Prepared

        /** The store is left as it was. */
        data class Refused(val reason: MemoryOnlyReason) : Prepared
    }

    /**
     * Step 5 of the open, in one transaction, before foreign keys and WAL: refuses a store a newer version wrote, then
     * checks an existing store's `meta` row against [scope] before any migration of it, runs the migrations from the
     * stored version, and writes a new store's `meta` row. A refusal, or a throw, changes nothing.
     *
     * @throws DamagedStore for a negative version, or a version without its `meta` table.
     */
    fun prepare(
        connection: SQLiteConnection,
        scope: ScopeKey,
        migrations: List<Migration> = this.migrations
    ): Prepared {
        connection.exec("BEGIN IMMEDIATE")
        try {
            val prepared = decide(connection, scope, migrations)
            connection.exec(if (prepared == Prepared.Ready) "COMMIT" else "ROLLBACK")
            return prepared
        } catch (e: Throwable) {
            connection.rollbackQuietly()
            throw e
        }
    }

    /** The store's version, `PRAGMA user_version`. */
    fun userVersion(connection: SQLiteConnection): Long = connection.queryLong("PRAGMA user_version") ?: 0

    private fun decide(connection: SQLiteConnection, scope: ScopeKey, migrations: List<Migration>): Prepared {
        val target = migrations.size.toLong()
        val stored = userVersion(connection)
        // No client writes a negative version, so its header is damaged, as Swift's store decides too.
        if (stored < 0) throw DamagedStore("a negative user_version")
        if (stored > target) return Prepared.Refused(MemoryOnlyReason.NEWER_VERSION)
        // Before any migration, so another scope's store is never migrated: version 1 has none to run.
        if (stored > 0 && !metaNames(connection, scope, stored)) return Prepared.Refused(MemoryOnlyReason.OTHER_SCOPE)
        if (stored == target) return Prepared.Ready
        migrations.drop(stored.toInt()).forEach { it.migrate(connection) }
        if (stored == 0L) {
            connection.exec(
                "INSERT INTO meta (id, schema_version, bucket, region) VALUES (1, ?, ?, ?)",
                target,
                scope.bucket,
                scope.region
            )
        } else {
            connection.exec("UPDATE meta SET schema_version = ? WHERE id = 1", target)
        }
        // A pragma takes no bound value; the version is this constant's, never input.
        connection.exec("PRAGMA user_version = $target")
        return Prepared.Ready
    }

    // Whether the meta row names the scope, in NFD as the scope is; a missing row is written, a missing table damage.
    private fun metaNames(connection: SQLiteConnection, scope: ScopeKey, stored: Long): Boolean {
        val tables = connection.queryLong("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'meta'")
        if (tables == 0L) throw DamagedStore("no meta table")
        val names = connection.prepare("SELECT bucket, region FROM meta WHERE id = 1").use { statement ->
            if (statement.step()) statement.getText(0) to statement.getText(1) else null
        }
        if (names == null) {
            connection.exec(
                "INSERT INTO meta (id, schema_version, bucket, region) VALUES (1, ?, ?, ?)",
                stored,
                scope.bucket,
                scope.region
            )
            return true
        }
        return names.first.toNfd() == scope.bucket && names.second.toNfd() == scope.region
    }

    private fun String.toNfd(): String = Normalizer.normalize(this, Normalizer.Form.NFD)

    // Version 1. Every statement is its own: SQLite compiles only the first statement of a string it is given.
    private fun createVersion1(connection: SQLiteConnection) {
        VERSION_1.forEach { connection.exec(it) }
    }

    private val VERSION_1 = listOf(
        """
        CREATE TABLE meta (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            schema_version INTEGER NOT NULL,
            bucket TEXT NOT NULL,
            region TEXT NOT NULL
        )
        """,
        """
        CREATE TABLE transfers (
            id TEXT PRIMARY KEY NOT NULL,
            revision INTEGER NOT NULL,
            sequence INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status TEXT NOT NULL,
            delivered INTEGER NOT NULL DEFAULT 0,
            object_key BLOB NOT NULL,
            created_at_ms INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL,
            content_type TEXT,
            metadata_json TEXT NOT NULL DEFAULT '{}',
            sse_algorithm TEXT,
            sse_kms_key_id TEXT,
            accelerate INTEGER NOT NULL DEFAULT 0,
            stall_timeout_ms INTEGER,
            local_path TEXT,
            partial_name TEXT,
            staged_name TEXT,
            source_size INTEGER,
            source_mtime_ns INTEGER,
            source_ctime_ns INTEGER,
            source_inode INTEGER,
            source_dev INTEGER,
            range_first INTEGER,
            range_last INTEGER,
            pinned_etag TEXT,
            restarted INTEGER NOT NULL DEFAULT 0,
            bytes_transferred INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER,
            upload_id TEXT,
            part_size INTEGER,
            result_etag TEXT,
            result_version_id TEXT,
            result_last_modified_ms INTEGER,
            result_size INTEGER,
            result_content_type TEXT,
            result_metadata_json TEXT,
            last_error_json TEXT,
            client_tag TEXT
        )
        """,
        """
        CREATE TABLE parts (
            transfer_id TEXT NOT NULL REFERENCES transfers (id) ON DELETE CASCADE,
            number INTEGER NOT NULL,
            size INTEGER NOT NULL,
            etag TEXT NOT NULL,
            updated_at_ms INTEGER NOT NULL,
            PRIMARY KEY (transfer_id, number)
        )
        """,
        "CREATE TABLE tombstones (id TEXT PRIMARY KEY NOT NULL, revision INTEGER NOT NULL)",
        "CREATE INDEX transfers_by_age ON transfers (created_at_ms, sequence, id)"
    ).map { it.trimIndent() }
}
