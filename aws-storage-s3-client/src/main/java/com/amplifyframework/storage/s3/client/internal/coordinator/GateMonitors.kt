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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate

/** Where a runtime's coordinators hear the run gate from (§5.8): the platform's monitors, or a test's fixed gate. */
internal interface GateMonitors {
    /** The gate now, which a coordinator built now starts from; lock-only, as the registry builds under its lock. */
    val gate: RunGate

    /** Whether a coordinator polls the importance every 30 s where §5.8 says, since an FGS has no callback. */
    val pollsImportance: Boolean

    /**
     * Starts watching, once, off the caller's thread: a coordinator's first submit or need for its store (a persisted
     * submit, a warm start, a hold run, and a list once it exists) calls it, so building a runtime or a coordinator
     * reads nothing from the context. Non-blocking.
     */
    fun start()

    /**
     * [listener] hears every grant and network change from now on, each monitor's in its order, starting with the
     * current ones; lock-only, so the registry's build may call it.
     */
    fun subscribe(listener: GateListener)

    /**
     * A coordinator's attached hold runs changed by [delta], each [withNetwork] if WorkManager gave it one: the grant
     * holds while the process has one, from API 31 one that is job-backed (§5.8).
     */
    fun holdRuns(delta: Int, withNetwork: Boolean)

    /** Reads the importance again, off the caller's thread, and posts a change: a coordinator's 30 s poll. */
    fun reread()

    companion object {
        /** [gate] at each build, with no subscription, hold count or poll: a test posts each change itself. */
        fun fixed(gate: () -> RunGate): GateMonitors = object : GateMonitors {
            override val gate: RunGate
                get() = gate()

            override val pollsImportance: Boolean
                get() = false

            override fun start() = Unit

            override fun subscribe(listener: GateListener) = Unit

            override fun holdRuns(delta: Int, withNetwork: Boolean) = Unit

            override fun reread() = Unit
        }
    }
}

/** What hears the monitors' changes: a coordinator, whose two calls only `trySend`, so they are safe under a lock. */
internal interface GateListener {
    fun grant(state: GrantState)

    fun network(state: NetworkState)
}
