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
package com.amplifyframework.storage.s3.client.internal.registry

import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import java.lang.ref.WeakReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The process's registry of the client contexts registered for each scope; the transfer coordinators join it later.
 * It holds contexts weakly, so registering never keeps a client alive. Its lock guards only map work: no app code, I/O
 * or SDK call runs under it.
 */
internal class CoordinatorRegistry(
    // A test seam: tests pass references they can clear, as the GC would, instead of waiting for a collection.
    private val newReference: (ServiceContext) -> WeakReference<ServiceContext> = { WeakReference(it) }
) {
    private val lock = ReentrantLock()
    private val contexts = HashMap<ScopeKey, MutableList<WeakReference<ServiceContext>>>()

    /**
     * Registers [context], weakly, for each of [scopes], after forgetting every entry the GC has cleared, in every
     * scope, not just these: the registry has no background sweeper, so this is its only sweep.
     */
    fun register(context: ServiceContext, scopes: Set<ScopeKey>) = lock.withLock {
        val lists = contexts.values.iterator()
        while (lists.hasNext()) {
            val entries = lists.next()
            entries.removeAll { it.get() == null }
            if (entries.isEmpty()) lists.remove()
        }
        scopes.forEach { scope -> contexts.getOrPut(scope) { mutableListOf() } += newReference(context) }
    }

    /** The live contexts registered for [scope], oldest first; each weak entry is read once. */
    fun contexts(scope: ScopeKey): List<ServiceContext> = lock.withLock {
        contexts[scope].orEmpty().mapNotNull { it.get() }
    }

    /** The number of registrations held, cleared ones included, so tests can check the sweep. */
    val entryCount: Int
        get() = lock.withLock { contexts.values.sumOf { it.size } }

    /** The number of scopes holding a registration, so tests can check that the sweep drops the scopes it empties. */
    val scopeCount: Int
        get() = lock.withLock { contexts.size }

    companion object {
        /** The registry every client registers in outside tests. */
        val shared = CoordinatorRegistry()
    }
}
