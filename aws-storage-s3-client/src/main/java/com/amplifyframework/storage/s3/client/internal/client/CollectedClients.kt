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

import com.amplifyframework.storage.s3.client.AmplifyS3Client
import java.lang.ref.Reference
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * A runtime's clients, each tracked weakly, and its context weakly too, so tracking keeps neither alive, even when the
 * app's providers reach the client (D36). A client the GC collects without close() whose context a transfer, an effect
 * or an abort still holds has that context closed as close() closes it: it then admits nothing, and its SDK clients
 * close once its last user is gone, as Swift's lifecycle marks its context closed as it deinitializes. A context
 * nothing else held went with its client, its SDK clients unclosed, as Swift's goes with its client. GC-timed and
 * without a Cleaner, which API 24 lacks: [closeCollected] polls, at each client's construction and after each
 * coordinator input. Thread-safe; nothing blocks.
 */
internal class CollectedClients {
    private val queue = ReferenceQueue<AmplifyS3Client>()

    // Kept reachable until polled: the JVM enqueues only a reference that is itself still reachable.
    private val tracked: MutableSet<Tracked> = ConcurrentHashMap.newKeySet()

    /** Tracks [client], whose context is [context]; returns its reference, which a test can enqueue as the GC would. */
    fun track(client: AmplifyS3Client, context: ServiceContext): Reference<AmplifyS3Client> =
        Tracked(client, context, queue).also { tracked += it }

    /** Closes the live context of each client the GC collected since the last call, once each, as close() does. */
    fun closeCollected() {
        while (true) {
            val collected = queue.poll() as? Tracked ?: return
            tracked -= collected
            collected.context.get()?.close()
        }
    }

    /** How many clients it tracks, collected and not yet polled included; tests. */
    val size: Int
        get() = tracked.size

    private class Tracked(
        client: AmplifyS3Client,
        context: ServiceContext,
        queue: ReferenceQueue<AmplifyS3Client>
    ) : WeakReference<AmplifyS3Client>(client, queue) {
        // Weakly: the context reaches the app's providers, so a strong one, reachable from the process's runtime, would
        // keep a client those providers reach from ever being collected, closed or not.
        val context = WeakReference(context)
    }
}
