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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A store that keeps its records in a [TransferTable], under the SQLite store's rules; coordinator tests use it in its
 * place. [open] reports [mode], [StoreMode.Persistent] to stand in for a store that holds its file. Its lock guards
 * only the table.
 */
internal class InMemoryTransferStore(private val mode: StoreMode = StoreMode.Persistent) : TransferStore {
    private val lock = ReentrantLock()
    private var table = TransferTable()
    private var closed = false

    override suspend fun open(): StoreMode = locked { mode }

    override suspend fun load(): List<StoredTransfer> = locked { table.load() }

    override suspend fun upsert(record: TransferRecord): Boolean = locked { table.upsert(record) }

    override suspend fun upsertPart(part: PartRecord, revision: Long): Boolean =
        locked { table.upsertPart(part, revision) }

    override suspend fun delete(id: TransferId): Long = locked { table.delete(id) }

    override suspend fun deleteAll(ids: List<TransferId>): List<Long> = locked { ids.map { table.delete(it) } }

    override suspend fun close() {
        lock.withLock {
            closed = true
            table = TransferTable()
        }
    }

    private inline fun <T> locked(block: () -> T): T = lock.withLock {
        if (closed) throw TransferStoreFailure.closed()
        block()
    }
}
