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
package com.amplifyframework.storage.s3.client.support

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.StoreWriter
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * SW-C9's negative control, a model in the tests only: the shape that ran each store write as an effect of its own, a
 * coroutine of its own. Nothing orders the writes, so over a [JitteredStore] a stale upsert can land after its
 * transfer's delete and bring the record back. The product has no switch back to it.
 */
internal class WritesAsEffects(private val store: TransferStore, private val scope: CoroutineScope) {
    /** Launches [write] of transfer [id] in a coroutine of its own. */
    fun enqueue(write: StoreWriter.Write, id: TransferId) {
        scope.launch {
            when (write) {
                is StoreWriter.Write.Upsert -> store.upsert(write.record)
                is StoreWriter.Write.Part -> store.upsertPart(write.part, write.revision)
                StoreWriter.Write.Delete -> store.delete(id)
                is StoreWriter.Write.DeleteAll -> store.deleteAll(write.ids)
            }
        }
    }
}

/**
 * A store whose every write first waits a jitter of under [JITTER_MS] from [random], as a write's scheduling and I/O
 * would, before [store] takes it: writes made at once by more than one coroutine then land in any order.
 */
internal class JitteredStore(private val store: TransferStore, private val random: Random) : TransferStore {
    override suspend fun open(): StoreMode = store.open()

    override suspend fun load(): List<StoredTransfer> = store.load()

    override suspend fun upsert(record: TransferRecord): Boolean {
        jitter()
        return store.upsert(record)
    }

    override suspend fun upsertPart(part: PartRecord, revision: Long): Boolean {
        jitter()
        return store.upsertPart(part, revision)
    }

    override suspend fun delete(id: TransferId): Long {
        jitter()
        return store.delete(id)
    }

    override suspend fun close() = store.close()

    private suspend fun jitter() = delay(random.nextLong(JITTER_MS))

    companion object {
        /** The widest jitter, in virtual milliseconds: wide, so ties, which keep their launch order, are rare. */
        const val JITTER_MS = 1_000L
    }
}
