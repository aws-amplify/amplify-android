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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.foundation.logging.AmplifyLogging
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.internal.transport.SdkTransport
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * What one client's operations and transfers work with: its settings, its identity ID provider, its SDK clients, its
 * bucket resolver and its transfers' transport. A transfer keeps the context of the client that started it, also once
 * that client is closed.
 *
 * Its users, the transfers that hold it until their delivery, their effects that carry it or its transport until their
 * results are applied, their aborts until their last try is answered, and its client's calls and transfer starts in
 * flight, share one atomic word with its closed bit (§5.16), so no admitted transfer, effect, call or bind meets its
 * SDK clients closed: they close once, when the context is closed, by its client's close() or by the runtime's poll
 * after the GC collected the client, and its last user is gone (D36). One that nothing holds once its client is
 * collected goes with it, its SDK clients unclosed. `s3Client` isn't one of them.
 */
internal class ServiceContext(
    val settings: ClientSettings,
    val identityIdProvider: IdentityIdProvider?,
    val clients: SdkClientCache,
    // Its client, weakly, so a transfer rebuilt from the store never binds a context the GC left behind (D36); null
    // only for the contexts tests make without a client.
    private val client: WeakReference<AmplifyS3Client>? = null,
    // Where its SDK clients close, since a close can shut the engine's sockets: never on the pump or an app's thread.
    closeOn: CoroutineDispatcher = Dispatchers.IO,
    // Where a close that fails is logged.
    logger: Logger = AmplifyLogging.logger<AmplifyS3Client>()
) {
    /** Resolves an operation's bucket to its scope, and gives the SDK client for a scope; its operations share it. */
    val buckets = BucketResolver(settings, clients)

    /** Sends its transfers' requests on [clients]' transfer clients, which it makes on first use (D41). */
    val transport: TransferTransport = SdkTransport(clients)

    private val users = UserCount { clients.close(closeOn, logger) }

    /** Whether its client's close() ran, or a poll found its client collected (D36): nothing new takes it. */
    val isClosed: Boolean
        get() = users.isClosed

    /** Whether a transfer rebuilt from the store may take it: its client neither closed nor collected (D36). */
    val isBindable: Boolean
        get() = !isClosed && !isCollected

    /** How many users hold it now; tests. */
    val userCount: Long
        get() = users.users

    // Its client's weak reference, read once (D36).
    private val isCollected: Boolean
        get() = client != null && client.get() == null

    /** Takes a user, for a transfer its client admits or a call or start it runs: false, taking nothing, once closed. */
    fun acquire(): Boolean = users.acquire()

    /** Takes a user for a transfer rebuilt from the store, as [acquire] does, unless its client was collected (D36). */
    fun acquireForBind(): Boolean = !isCollected && users.acquire()

    /**
     * Takes one more user for a holder of one, also once it is closed: an effect's or an abort's, which can outlive its
     * transfer.
     */
    fun retain() = users.retain()

    /** Gives back a user; the last one after [close] has the SDK clients closed on the close lane. */
    fun release() = users.release()

    /**
     * Closes it for good, and returns whether this call did: nothing new takes a user, and its SDK clients are closed
     * on its close lane, now if no user holds it, else once the last one gives it back.
     */
    fun close(): Boolean = users.close()
}
