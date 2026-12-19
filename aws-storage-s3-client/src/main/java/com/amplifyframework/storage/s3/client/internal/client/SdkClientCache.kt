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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.withConfig
import aws.smithy.kotlin.runtime.client.LogMode
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.internal.coordinator.GuardedLogger
import com.amplifyframework.storage.s3.client.internal.transport.TransferProgressInterceptor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/**
 * One client's SDK clients, of three kinds, each one per region and acceleration setting: request clients for the
 * request APIs; data clients for the transfer requests that carry an object's bytes, PutObject, UploadPart and
 * GetObject; and control clients for a transfer's Create, Complete, Abort, ListParts and HeadObject, never accelerated.
 * [root], a copy of `s3Client` made in the constructor, is the request client of the default region without
 * acceleration; every other client is a copy of [root], made on first use. Request copies keep `configureClient`'s
 * settings. Transfer copies replace its retry strategy and its attempt and call timeouts (D41); data copies also log
 * nothing, since Swift's URLSession transfers log nothing, while control copies keep its log mode, as Swift's control
 * calls do. All keep the user-agent interceptor, and share the engine, the credentials and the learned clock skew; none
 * is `s3Client`, so closing `s3Client` breaks none of them. [close] closes every one of them once, and from then on the
 * cache hands out none (§5.16).
 */
internal class SdkClientCache(
    private val root: S3Client,
    defaultRegion: String,
    // Test seams, as copy is: the client always copies transfer clients with dataCopyOf and controlCopyOf.
    private val dataCopy: (root: S3Client, region: String, accelerate: Boolean) -> S3Client = ::dataCopyOf,
    private val controlCopy: (root: S3Client, region: String) -> S3Client = ::controlCopyOf,
    // A test seam: tests count or hold the copies; the client always copies with copyOf.
    private val copy: (root: S3Client, region: String, accelerate: Boolean) -> S3Client = ::copyOf
) {
    private enum class Kind { REQUEST, DATA, CONTROL }

    private data class Key(val kind: Kind, val region: String, val accelerate: Boolean)

    private val lock = ReentrantLock()
    private val clients = hashMapOf(Key(Kind.REQUEST, defaultRegion, accelerate = false) to root)

    // Guarded by lock: set once by close, after which nothing is made or handed out.
    private var closed = false

    // Completed by close's task once it has closed every client.
    private val allClosed = CompletableDeferred<Unit>()

    /**
     * The client for [region], with acceleration or without; every call for one pair returns one instance.
     *
     * @throws AmplifyS3ConfigurationException, the closed-client error, once [close] has run.
     */
    fun client(region: String, accelerate: Boolean): S3Client = lookup(Key(Kind.REQUEST, region, accelerate))

    /**
     * The data client for [region], with acceleration or without (D41): one attempt per call, no timeout, no logging,
     * and the progress interceptor; every call for one pair returns one instance.
     *
     * @throws AmplifyS3ConfigurationException, the closed-client error, once [close] has run.
     */
    fun dataClient(region: String, accelerate: Boolean): S3Client = lookup(Key(Kind.DATA, region, accelerate))

    /**
     * The control client for [region] (D41): one attempt per call and no timeout, with `configureClient`'s log mode,
     * never accelerated (D33); every call for one region returns one instance.
     *
     * @throws AmplifyS3ConfigurationException, the closed-client error, once [close] has run.
     */
    fun controlClient(region: String): S3Client = lookup(Key(Kind.CONTROL, region, accelerate = false))

    // Every kind's lookup: a closed cache hands out nothing and keeps nothing it makes.
    private fun lookup(key: Key): S3Client {
        lock.withLock {
            if (closed) throw ClientLifecycle.closedClient()
            clients[key]
        }?.let { return it }
        // Made outside the lock, which guards only the map; when two first calls race, the first stored wins and the
        // other copy is closed at once, so it holds no share of the engine, as is a copy made while the cache closed.
        val made = when (key.kind) {
            Kind.REQUEST -> copy(root, key.region, key.accelerate)
            Kind.DATA -> dataCopy(root, key.region, key.accelerate)
            Kind.CONTROL -> controlCopy(root, key.region)
        }
        val stored = lock.withLock { if (closed) null else clients.getOrPut(key) { made } }
        if (stored !== made) made.close()
        return stored ?: throw ClientLifecycle.closedClient()
    }

    /**
     * Closes [root] and every copy, of every kind, once, on [dispatcher], since a close can shut the engine's
     * sockets; a close that throws, an exception or an error, is logged to [logger] at debug, by class, and the others
     * still close. From the call on, a lookup of any kind fails and makes nothing; a later call does nothing.
     */
    fun close(dispatcher: CoroutineDispatcher, logger: Logger) {
        val closing = lock.withLock {
            if (closed) return
            closed = true
            clients.values.toList()
        }
        val guarded = GuardedLogger.of(logger)
        dispatcher.dispatch(
            EmptyCoroutineContext,
            Runnable {
                closing.forEach { closeOne(it, guarded) }
                allClosed.complete(Unit)
            }
        )
    }

    /** Returns once [close]'s task has closed the root and every copy; tests. */
    suspend fun awaitClosed() = allClosed.await()

    private companion object {
        // A close that throws, as an SDK-managed engine's or credentials provider's can, mustn't keep the others open
        // or end the lane's thread, which on Android would end the process.
        fun closeOne(client: S3Client, logger: Logger) = try {
            client.close()
        } catch (e: Throwable) {
            logger.debug { "An SDK client of a closed AmplifyS3Client failed to close: ${e.javaClass.name}." }
        }

        fun copyOf(root: S3Client, region: String, accelerate: Boolean): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = accelerate
        }

        // No logging, which would read a counted body whole before OkHttp sends it, and a download's into memory; set,
        // since a copy keeps the log mode configureClient gave the root.
        fun dataCopyOf(root: S3Client, region: String, accelerate: Boolean): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = accelerate
            transferPolicy()
            logMode = LogMode.Default
            interceptors += TransferProgressInterceptor
        }

        // configureClient's log mode, bodies included, as Swift's control calls log by its clientLogMode.
        fun controlCopyOf(root: S3Client, region: String): S3Client = root.withConfig {
            this.region = region
            enableAccelerate = false
            transferPolicy()
        }

        // configureClient's retries and timeouts stay with the request copies: a transfer retries by the engine's
        // policy (D8, D41), and its stall watchdog and the engine's socket timeouts bound a part a request's timeout
        // would cut.
        fun S3Client.Config.Builder.transferPolicy() {
            retryStrategy { maxAttempts = 1 }
            attemptTimeout = null
            callTimeout = null
        }
    }
}
