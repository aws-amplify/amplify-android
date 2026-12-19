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

import android.content.Context
import android.os.storage.StorageManager
import com.amplifyframework.foundation.logging.AmplifyLogging
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.internal.GcReleaseQueue
import com.amplifyframework.storage.s3.client.internal.ReleaseQueue
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.monitor.PlatformMonitors
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.transport.AndroidDownloadFiles
import com.amplifyframework.storage.s3.client.internal.transport.AndroidFileInspector
import com.amplifyframework.storage.s3.client.internal.transport.AndroidStagingFiles
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFiles
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.StagingFiles
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import com.amplifyframework.storage.s3.client.internal.work.WorkManagerHoldScheduler
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * What every coordinator of a runtime is built with: all of it injected (§5.3), so tests run the whole engine on one
 * test dispatcher with virtual time and fakes.
 */
internal class EngineEnvironment(
    val dispatchers: EngineDispatchers = EngineDispatchers(),
    /** Where handles resume their waiters and collectors, never on the pump (T10). */
    val delivery: TransferDelivery = TransferDelivery.shared,
    val clock: EngineClock = EngineClock.Default,
    /**
     * The retry policy's jitter, which every coordinator's pump draws from: thread-safe, as `Random.Default` is, unless
     * one thread runs every pump, as a test's dispatcher does.
     */
    val random: Random = Random.Default,
    /**
     * Where coordinators hear the run gate: the gate each starts from, read lock-only when it is built, then each
     * change in order. Tests default to a visible process on a usable network, which they change by posting.
     */
    val monitors: GateMonitors = GateMonitors.fixed { RunGate.UNMONITORED },
    /** The process's WorkManager for the hold work; null for a test engine that keeps no hold (§5.9). */
    val holds: HoldScheduler? = null,
    logger: Logger = AmplifyLogging.logger<AmplifyS3Client>(),
    /**
     * A scope's store, given the writer's lane, so the writer's calls don't switch threads; it opens nothing yet, and
     * logs through [logger].
     */
    val stores: (scope: ScopeKey, writerLane: CoroutineDispatcher) -> TransferStore,
    /**
     * Where a scope's files go, its staging directory included. A call reads the app's directory, which creates it, so
     * only work off the pump makes one: effects, the store writer, and the store's load for an unfinished uploadData's
     * copy. The default, for test engines that stage and sweep nothing, has no files.
     */
    val locations: (ScopeKey) -> TransferStoreLocation = { error("This engine keeps no files.") },
    /**
     * Whether a scope's store file exists: file I/O, read off the pump by the warm start (§5.4), and on the writer's
     * lane after a load that couldn't reach the store. The default, for test engines whose stores keep no files, finds
     * none.
     */
    val storeExists: (ScopeKey) -> Boolean = { false },
    /** Whether the user has unlocked the device since it started, read off the pump: a test engine's always has. */
    val userUnlocked: () -> Boolean = { true },
    /** The transport a client context's transfers send through: the context's own, over its transfer clients. */
    val transports: (ServiceContext) -> TransferTransport = { it.transport },
    /** Reads an upload source's identity, on the blocking-I/O lane: `Os.stat` unless a test passes its own. */
    val inspector: FileInspector = AndroidFileInspector(),
    /**
     * Checks, sizes and renames a file download's local file, on the blocking-I/O lane: `Os` and `StatFs` unless a
     * test passes its own, and the app's StorageManager in production.
     */
    val downloadFiles: DownloadFiles = AndroidDownloadFiles(),
    /** The sink of a file download's partial file that reattach rebuilds: a test seam, so a test can refuse its open. */
    val partialFiles: (File) -> PartialFileSink = { PartialFileSink(it) },
    /**
     * Makes uploadData's staging directory and reads the room its staging needs, in its effect, the room by the rule
     * [downloadFiles]' free space follows: `Os.mkdir` and `StatFs` unless a test passes its own, and in production the
     * app's StorageManager once StatFs falls short.
     */
    val stagingFiles: StagingFiles = AndroidStagingFiles(),
    /** A coordinator's own release queue, since a poll drains every release. */
    val releaseQueues: () -> ReleaseQueue = ::GcReleaseQueue,
    /** Runs an effect's body: a test seam, so a test can answer an effect whose body a later PR writes. */
    val runEffect: suspend (EffectRequest) -> EffectOutcome = ::perform,
    /**
     * How long startup cleanup waits to run again while the store has records, in the clock's nanoseconds (§5.18);
     * null for never, as most engine tests have it, since their `advanceUntilIdle` would reach it.
     */
    val cleanupInterval: Long? = StartupCleanup.RERUN_INTERVAL
) {
    /** Where the engine logs, behind one guard: a sink of the app's that throws loses its log, and changes nothing. */
    val logger: Logger = GuardedLogger.of(logger)

    /** How every machine's failed requests are retried, with [random]'s jitter. */
    val retryPolicy = RetryPolicy(random)

    companion object {
        /**
         * The process's environment: each scope's store and files in [baseDirectory], else in `noBackupFilesDir`; the
         * platform's grant and network monitors, which start at a coordinator's first work; and WorkManager for the
         * hold work. Building it reads nothing from [appContext].
         */
        fun production(
            appContext: Context,
            baseDirectory: File? = null,
            clock: EngineClock = EngineClock.Default,
            logger: Logger = AmplifyLogging.logger<AmplifyS3Client>(),
            // A test seam: dispatchers a test runs itself, so it sees what a client's construction leaves to run.
            dispatchers: EngineDispatchers = EngineDispatchers()
        ): EngineEnvironment {
            // The stores log behind the coordinators' guard, since their warnings sit inside their opens and loads.
            val guarded = GuardedLogger.of(logger)
            val storage = { appContext.getSystemService(StorageManager::class.java) }
            val locations = { scope: ScopeKey ->
                TransferStoreLocation(TransferStoreLocation.directory(appContext, baseDirectory), scope.hash16)
            }
            val unlocked = { SQLiteTransferStore.isUserUnlocked(appContext) }
            return EngineEnvironment(
                dispatchers = dispatchers,
                clock = clock,
                monitors = PlatformMonitors.create(appContext, guarded),
                holds = WorkManagerHoldScheduler(appContext, guarded),
                logger = guarded,
                stores = { scope, lane ->
                    SQLiteTransferStore.create(appContext, baseDirectory, scope, lane, clock, guarded)
                },
                locations = locations,
                // Before the first unlock no file can be seen, so none is looked for; after it, reading
                // noBackupFilesDir makes that empty directory if it is missing, the platform's own, never the client's.
                storeExists = { scope -> unlocked() && locations(scope).storeFile.isFile },
                userUnlocked = unlocked,
                // Looked up at the first free-space check, on the blocking-I/O lane: never under the runtime's lock.
                downloadFiles = AndroidDownloadFiles(storage = storage),
                // Looked up at the first check StatFs can't pass, in an effect: never under the runtime's lock.
                stagingFiles = AndroidStagingFiles(storage = storage)
            )
        }
    }
}

/**
 * The dispatchers a coordinator derives its lanes from: [io] for SDK calls and its one-at-a-time writer and file lanes,
 * [default] for its pump, and [wake] for its wake, whose `delay` must run on the environment's clock. The wake's is the
 * default dispatcher, as Swift's wake runs on the cooperative pool, so a tick reads the time once it runs there: a busy
 * dispatcher can make it late, which only delays a stall or a backoff (§5.19).
 */
internal class EngineDispatchers(
    val io: CoroutineDispatcher = Dispatchers.IO,
    val default: CoroutineDispatcher = Dispatchers.Default,
    val wake: CoroutineDispatcher = Dispatchers.Default
)
