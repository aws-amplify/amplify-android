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

/** What the registry keeps per scope: a coordinator it can hand a registered client's context to, lock-only. */
internal interface ScopeCoordinator {
    /** Takes [context] for transfers no client submitted; must only `trySend`, since the registry's lock is held. */
    fun bind(context: ServiceContext)
}

/**
 * A runtime's registry: one coordinator per scope, built on first use and kept for the process (D39), and the client
 * contexts registered for each scope, held weakly, so registering never keeps a client alive. Scopes are NFD keys, so
 * two spellings of one name share a coordinator. Its lock guards only map work and [build], which must be lock-only:
 * no app code, I/O, suspension or SDK call runs under it.
 */
internal class CoordinatorRegistry<C : ScopeCoordinator>(
    private val build: (ScopeKey) -> C,
    // A test seam: tests pass references they can clear, as the GC would, instead of waiting for a collection.
    private val newReference: (ServiceContext) -> WeakReference<ServiceContext> = { WeakReference(it) }
) {
    private val lock = ReentrantLock()
    private val contexts = HashMap<ScopeKey, MutableList<WeakReference<ServiceContext>>>()
    private val coordinators = LinkedHashMap<ScopeKey, C>()
    private var closed = false

    /**
     * Registers [context], weakly, for each of [scopes], after forgetting every entry the GC has cleared, in every
     * scope, not just these: the registry has no background sweeper, so this is its only sweep. A scope whose
     * coordinator exists binds the context at once.
     */
    fun register(context: ServiceContext, scopes: Set<ScopeKey>) = lock.withLock {
        val lists = contexts.values.iterator()
        while (lists.hasNext()) {
            val entries = lists.next()
            entries.removeAll { it.get() == null }
            if (entries.isEmpty()) lists.remove()
        }
        scopes.forEach { scope ->
            contexts.getOrPut(scope) { mutableListOf() } += newReference(context)
            coordinators[scope]?.bind(context)
        }
    }

    /** The live contexts registered for [scope], oldest first; each weak entry is read once. */
    fun contexts(scope: ScopeKey): List<ServiceContext> = lock.withLock {
        contexts[scope].orEmpty().mapNotNull { it.get() }
    }

    /**
     * [scope]'s coordinator, built on the first call for it, lock-only, and the same instance at every later call.
     *
     * @throws IllegalStateException for a scope with no coordinator once the registry is closed, which only tests do;
     *   a coordinator built before is still returned.
     */
    fun coordinator(scope: ScopeKey): C = lock.withLock {
        coordinators[scope] ?: run {
            check(!closed) { "The transfer runtime has stopped." }
            build(scope).also { coordinators[scope] = it }
        }
    }

    /** Every coordinator built so far, oldest first. */
    val all: List<C>
        get() = lock.withLock { coordinators.values.toList() }

    /** Builds no coordinator from now on, and returns those built, to be stopped; tests only. */
    fun close(): List<C> = lock.withLock {
        closed = true
        coordinators.values.toList()
    }

    /** The number of registrations held, cleared ones included, so tests can check the sweep. */
    val entryCount: Int
        get() = lock.withLock { contexts.values.sumOf { it.size } }

    /** The number of scopes holding a registration, so tests can check that the sweep drops the scopes it empties. */
    val scopeCount: Int
        get() = lock.withLock { contexts.size }
}
