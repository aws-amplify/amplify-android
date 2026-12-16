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
import androidx.sqlite.SQLiteStatement

/** SQLite's result for a file that isn't a well-formed database: a damaged page or schema. */
internal const val SQLITE_CORRUPT = 11

/** SQLite's result for a file that isn't a database at all. */
internal const val SQLITE_NOTADB = 26

private val RESULT_CODE = Regex("""^Error code: (-?\d+)""")

/**
 * SQLite's result code in [error], which the bundled driver writes at the start of its message as "Error code: N", on
 * Android in `android.database.SQLException` and on the JVM in `androidx.sqlite.SQLiteException`; null otherwise.
 */
internal fun sqliteResultCode(error: Throwable): Int? =
    error.message?.let { RESULT_CODE.find(it) }?.groupValues?.get(1)?.toIntOrNull()

/** Whether [code], primary or extended, says the file is damaged or not a database. */
internal fun isDamage(code: Int): Boolean = (code and 0xFF).let { it == SQLITE_CORRUPT || it == SQLITE_NOTADB }

/** Whether [error] says the store's file is damaged: SQLite's code for it, from any statement, or [DamagedStore]. */
internal fun isDamage(error: Throwable): Boolean =
    error is DamagedStore || sqliteResultCode(error)?.let { isDamage(it) } == true

/** For logs: SQLite's code, the column the store can't read or write, or the error's class; never its message. */
internal fun describe(error: Throwable): String = when (error) {
    is UndecodableColumn -> "an unreadable ${error.column} value"
    is UnstorableValue -> "an unstorable ${error.column} value"
    is MissingColumn -> "no ${error.column} column"
    is DamagedStore -> error.detail
    else -> sqliteResultCode(error)?.let { "SQLite error $it" } ?: error.javaClass.simpleName
}

/** Runs [sql] once with [args] bound in order, and steps it once: for statements whose rows, if any, don't matter. */
internal fun SQLiteConnection.exec(sql: String, vararg args: Any?) {
    prepare(sql).use { statement ->
        statement.bindAll(args)
        statement.step()
    }
}

/** The first column of [sql]'s first row as a number; null for no row or a NULL. */
internal fun SQLiteConnection.queryLong(sql: String, vararg args: Any?): Long? = prepare(sql).use { statement ->
    statement.bindAll(args)
    if (statement.step() && !statement.isNull(0)) statement.getLong(0) else null
}

/** The first column of [sql]'s first row as text; null for no row or a NULL. */
internal fun SQLiteConnection.queryText(sql: String, vararg args: Any?): String? = prepare(sql).use { statement ->
    statement.bindAll(args)
    if (statement.step() && !statement.isNull(0)) statement.getText(0) else null
}

/**
 * Runs [block] in a `BEGIN IMMEDIATE` transaction, committed if it returns and rolled back if it throws. Not inline,
 * so no `return` in [block] can leave the transaction open.
 */
internal fun <T> SQLiteConnection.immediateTransaction(block: () -> T): T {
    exec("BEGIN IMMEDIATE")
    try {
        val result = block()
        exec("COMMIT")
        return result
    } catch (e: Throwable) {
        rollbackQuietly()
        throw e
    }
}

/** Rolls back the transaction, if there is one; a failure to roll back changes nothing for the caller's error. */
internal fun SQLiteConnection.rollbackQuietly() {
    try {
        if (inTransaction()) exec("ROLLBACK")
    } catch (_: Exception) {
        // SQLite rolls back by itself whatever it couldn't; the caller already has the error that matters.
    }
}

/** Closes the connection, ignoring a failure: the store is letting go of it either way. */
internal fun SQLiteConnection.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
        // A connection that fails to close holds nothing the store will use again.
    }
}

/** Binds [values] to the statement's parameters, from 1: every value is bound, never written into SQL. */
internal fun SQLiteStatement.bindAll(values: Array<out Any?>) {
    values.forEachIndexed { index, value ->
        val position = index + 1
        when (value) {
            null -> bindNull(position)
            is String -> bindText(position, value)
            is Long -> bindLong(position, value)
            is Int -> bindLong(position, value.toLong())
            is Boolean -> bindLong(position, if (value) 1 else 0)
            is ByteArray -> bindBlob(position, value)
            else -> throw IllegalArgumentException("No binding for ${value.javaClass.simpleName}")
        }
    }
}
