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

import androidx.work.ExistingWorkPolicy
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.GcReleaseQueue
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineDispatchers
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.GateMonitors
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** A clock on [scheduler]'s virtual time: monotonic nanoseconds from 0, and a wall clock from [EPOCH_MS] on. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SchedulerClock(private val scheduler: TestCoroutineScheduler) : EngineClock {
    /** Moves the wall clock, and only it, as a clock change would. */
    @Volatile
    var wallOffsetMs = 0L

    override fun now(): Long = scheduler.currentTime * 1_000_000

    override fun wallNow(): Long = EPOCH_MS + scheduler.currentTime + wallOffsetMs
}

/** A client context with the test configuration and [identityIdProvider]; it sends nothing. */
internal fun testContext(identityIdProvider: IdentityIdProvider? = null) = ServiceContext(
    settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
    identityIdProvider = identityIdProvider,
    clients = SdkClientCache(mockk(), testConfiguration.region)
)

/**
 * One coordinator test's engine (§7): a runtime whose every lane is one StandardTestDispatcher on [scheduler], with a
 * fake transport unless [transports] gives a context its own, the JVM's file inspector unless a test passes its own,
 * [stores] (a recording one for every scope unless a test passes its own, given the writer's lane), a manual release
 * queue per coordinator, timed as the GC's when [timedReleases], a clock on virtual time, the jitter of [random], seeded
 * unless a test passes its own, coordinators that start from [gate] unless a test passes its own [monitors], a machine
 * log, [logger], and effects that run as [runEffect] does, the real bodies unless a test answers one itself. With
 * [holds] it keeps its hold through a [FakeHoldScheduler] over [work], and with [workManager] through that real
 * WorkManager scheduler; else it keeps none, as the tests of PRs before the hold expect. With [gcReleases] its
 * coordinators get the GC's own release queues instead of manual ones. Its file downloads' local files are checked and
 * renamed by [files], the JVM's, with their fake free space. Each scope's files, its staging directory among them, are
 * in [directory], a test's own, and the room staging finds is [stagingFiles]'; an engine without [directory] stages
 * nothing that succeeds, and startup cleanup sweeps nothing. A file download reattach rebuilds writes its partial
 * through [partialFiles]' sink. The cleanup runs again only with a [cleanupInterval]. A client's warm start, and a load
 * that can't reach a store, find a scope's store file where [storeExists] says, by default nowhere, as its stores keep
 * none; the device is unlocked where [userUnlocked] says, by default always. Nothing runs until the test advances the
 * scheduler.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class EngineHarness(
    scheduler: TestCoroutineScheduler,
    val store: RecordingTransferStore = RecordingTransferStore(),
    val logger: RecordingLogger = RecordingLogger(),
    private val stores: EngineHarness.(ScopeKey, CoroutineDispatcher) -> TransferStore = { _, _ -> store },
    runEffect: suspend (EffectRequest) -> EffectOutcome = ::perform,
    random: Random = Random(17),
    gate: () -> RunGate = { RunGate.UNMONITORED },
    timedReleases: Boolean = false,
    inspector: FileInspector = JvmFileInspector,
    monitors: GateMonitors? = null,
    holds: Boolean = false,
    work: FakeWorkDatabase = FakeWorkDatabase { EPOCH_MS + scheduler.currentTime },
    /** A real WorkManager scheduler in place of the fake, for the tests that run WorkManager itself. */
    workManager: HoldScheduler? = null,
    gcReleases: Boolean = false,
    val files: JvmDownloadFiles = JvmDownloadFiles(),
    val directory: File? = null,
    val stagingFiles: JvmStagingFiles = JvmStagingFiles(),
    private val transports: EngineHarness.(ServiceContext) -> TransferTransport = { transport },
    partialFiles: (File) -> PartialFileSink = { PartialFileSink(it) },
    /** Where handles resume their waiters: the test's dispatcher unless a test passes one, as an unconfined lane. */
    delivery: TransferDelivery? = null,
    // Off unless a test asks: every other engine test's advanceUntilIdle would reach a 24 h re-run.
    cleanupInterval: Long? = null,
    storeExists: (ScopeKey) -> Boolean = { false },
    userUnlocked: () -> Boolean = { true }
) {
    val dispatcher = StandardTestDispatcher(scheduler)
    val transport = FakeTransport()
    val log = MachineLog()
    val clock = SchedulerClock(scheduler)
    val delivery = delivery ?: TransferDelivery(dispatcher)
    val context = testContext()

    /** The release queues the runtime gave its coordinators, one each, oldest first. */
    val releaseQueues = CopyOnWriteArrayList<ManualReleaseQueue>()

    // Weakly, so a test can see a context collected that only its transfers' requests held.
    private val madeFor = CopyOnWriteArrayList<WeakReference<ServiceContext>>()

    /**
     * The client context each request's transport was made for, oldest first: one per attempt and abort; null for one
     * collected since.
     */
    val transportContexts: List<ServiceContext?>
        get() = madeFor.map { it.get() }

    /** The fake WorkManager the engine keeps its hold through; null for an engine that keeps none. */
    val holds: FakeHoldScheduler? =
        if (holds) FakeHoldScheduler(work, CoroutineScope(SupervisorJob() + dispatcher)) { runtime } else null

    // Real WorkManager's scheduler, if a test passes one, counting the enqueues made off the pump (G6).
    private val realHolds: PumpCheckedScheduler? = workManager?.let(::PumpCheckedScheduler)

    // The scopes' files, if a test passes them, counting the lookups made on the pump, which makes none.
    private val checkedLocations: PumpCheckedLocations? =
        directory?.let { root -> PumpCheckedLocations { scope -> TransferStoreLocation(root, scope.hash16) } }

    val environment = EngineEnvironment(
        dispatchers = EngineDispatchers(io = dispatcher, default = dispatcher, wake = dispatcher),
        delivery = this.delivery,
        clock = clock,
        random = random,
        monitors = monitors ?: GateMonitors.fixed(gate),
        holds = realHolds ?: this.holds,
        logger = logger,
        stores = { scope, lane -> stores(scope, lane) },
        locations = checkedLocations ?: { error("This engine keeps no files.") },
        storeExists = storeExists,
        userUnlocked = userUnlocked,
        transports = { context ->
            madeFor += WeakReference(context)
            transports(context)
        },
        inspector = inspector,
        downloadFiles = files,
        partialFiles = partialFiles,
        stagingFiles = stagingFiles,
        releaseQueues = {
            if (gcReleases) GcReleaseQueue() else ManualReleaseQueue(timedReleases).also { releaseQueues += it }
        },
        runEffect = runEffect,
        cleanupInterval = cleanupInterval
    )

    /** Where [scope]'s uploadData stages its files. */
    fun stagingDirectory(scope: ScopeKey = photos): File = location(scope).stagingDirectory

    private fun location(scope: ScopeKey) =
        TransferStoreLocation(checkNotNull(directory) { "This engine keeps no files." }, scope.hash16)

    /** The names of the files [scope]'s staging directory holds, sorted; none while it doesn't exist. */
    fun stagedFiles(scope: ScopeKey = photos): List<String> = stagingDirectory(scope).list().orEmpty().sorted()

    val runtime = TransferRuntime(environment)

    /** The scope [photos]'s coordinator, built on first use. */
    val coordinator: TransferCoordinator
        get() = runtime.registry.coordinator(photos)

    /** A test machine that logs into [log]; with [retries] it retries by the policy, and stalls by [stallTimeout]. */
    fun machine(
        persists: Boolean = false,
        startsAttempt: Boolean = true,
        cancelsItsAttempts: Boolean = true,
        id: TransferId = TransferId.random(),
        retries: Boolean = false,
        stallTimeout: S3StallTimeout = S3StallTimeout.Disabled,
        ignoresDue: Boolean = false
    ) = TestTransferMachine(
        log = log,
        id = id,
        persists = persists,
        startsAttempt = startsAttempt,
        cancelsItsAttempts = cancelsItsAttempts,
        retries = retries,
        stallTimeout = stallTimeout,
        ignoresDue = ignoresDue
    )

    /**
     * Submits [machine]'s transfer to [coordinator] as a transfer API would: a handle and an operation of its own, and,
     * when [persisted], records of [kind].
     */
    fun submit(
        machine: TransferMachine,
        id: TransferId,
        persisted: Boolean = false,
        context: ServiceContext = this.context,
        coordinator: TransferCoordinator = this.coordinator,
        kind: TransferKind = TransferKind.UPLOAD_FILE
    ): Submitted {
        val handle = TransferHandle<S3UploadResult>(id, WAITING, coordinator.control, delivery)
        val operation = S3Operation(handle)
        val persistedAs = kind.takeIf { persisted }
        coordinator.submit(TransferRequest(id, persistedAs, machine, HandleRef.upload(handle), operation, context))
        return Submitted(id, handle, operation)
    }

    /** Submits a test machine's transfer; see [submit]. */
    fun submit(
        machine: TestTransferMachine,
        persisted: Boolean = false,
        context: ServiceContext = this.context,
        coordinator: TransferCoordinator = this.coordinator
    ) = submit(machine, machine.id, persisted, context, coordinator)

    /** Releases transfer [id]'s operation as a collection would, in the queue of the coordinator that tracks it. */
    fun release(id: TransferId) = releaseQueues.forEach { it.release(id) }

    /**
     * What every engine test checks once its runtime has stopped: no machine call ran off its pump (§7 rule 4), no
     * transport call was unscripted, every hold enqueue, to the fake WorkManager or a real one, was made on the pump
     * (G6), and no pump looked up a scope's files, as the first lookup reads the app's directory, which creates it.
     */
    fun checkEnd() {
        withClue("machine calls off the pump") { log.offPumpCount shouldBe 0 }
        withClue("unscripted transport calls") { transport.unscripted.shouldBeEmpty() }
        withClue("hold enqueues off the pump") {
            holds?.enqueues.orEmpty().filterNot { it.onPump }.shouldBeEmpty()
            (realHolds?.offPump?.get() ?: 0) shouldBe 0
        }
        withClue("scope files looked up on the pump") { (checkedLocations?.onPump?.get() ?: 0) shouldBe 0 }
    }

    /**
     * Runs [body], then stops the runtime and checks its end. A body that fails releases the store's holds and kills
     * the runtime instead, so a store call it left held, shielded or not, can't hide the failure.
     */
    suspend fun running(body: suspend (EngineHarness) -> Unit) {
        try {
            body(this)
        } catch (e: Throwable) {
            // Released first: the kill closes the store, and a close held at a gate the body left shut would never end.
            store.release()
            runtime.killForTests()
            throw e
        }
        runtime.shutdownForTests()
        checkEnd()
    }

    companion object {
        val WAITING = S3TransferProgress(0, 100, S3TransferState.WAITING)
    }
}

/**
 * Runs [body] with an engine on runTest's scheduler, its effects run as [runEffect] does, its sources inspected by
 * [inspector], its coordinators hearing [monitors] if a test passes them, its releases the GC's with [gcReleases], its
 * file downloads' local files on [files], its scopes' files in [directory] with the room [stagingFiles] gives, its
 * rebuilt file downloads' partials through [partialFiles]' sinks, its cleanup run again every [cleanupInterval], its
 * store files where [storeExists] says, bounded at [timeout] (D67), then stops the engine's runtime and checks what
 * every engine test must ([EngineHarness.checkEnd]); a body that fails kills the runtime instead
 * ([EngineHarness.running]).
 */
internal fun engineTest(
    store: RecordingTransferStore = RecordingTransferStore(),
    logger: RecordingLogger = RecordingLogger(),
    timeout: Duration = 10.seconds,
    runEffect: suspend (EffectRequest) -> EffectOutcome = ::perform,
    random: Random = Random(17),
    gate: () -> RunGate = { RunGate.UNMONITORED },
    timedReleases: Boolean = false,
    inspector: FileInspector = JvmFileInspector,
    holds: Boolean = false,
    monitors: GateMonitors? = null,
    gcReleases: Boolean = false,
    files: JvmDownloadFiles = JvmDownloadFiles(),
    directory: File? = null,
    stagingFiles: JvmStagingFiles = JvmStagingFiles(),
    partialFiles: (File) -> PartialFileSink = { PartialFileSink(it) },
    cleanupInterval: Long? = null,
    storeExists: (ScopeKey) -> Boolean = { false },
    body: suspend TestScope.(EngineHarness) -> Unit
): TestResult = runTest(timeout = timeout) {
    val engine = EngineHarness(
        testScheduler,
        store,
        logger,
        runEffect = runEffect,
        random = random,
        gate = gate,
        timedReleases = timedReleases,
        inspector = inspector,
        monitors = monitors,
        holds = holds,
        gcReleases = gcReleases,
        files = files,
        directory = directory,
        stagingFiles = stagingFiles,
        partialFiles = partialFiles,
        cleanupInterval = cleanupInterval,
        storeExists = storeExists
    )
    engine.running { body(it) }
}

/** [delegate], a real WorkManager scheduler, counting the enqueues made off a coordinator's pump (G6). */
private class PumpCheckedScheduler(private val delegate: HoldScheduler) : HoldScheduler by delegate {
    val offPump = AtomicInteger()

    override fun enqueue(scope: ScopeKey, policy: ExistingWorkPolicy, expedited: Boolean, done: (Throwable?) -> Unit) {
        if (!PumpDispatcher.isCurrent) offPump.incrementAndGet()
        delegate.enqueue(scope, policy, expedited, done)
    }
}

/** [delegate], where the scopes' files are, counting the lookups made on a coordinator's pump, which makes none. */
private class PumpCheckedLocations(private val delegate: (ScopeKey) -> TransferStoreLocation) :
    (ScopeKey) -> TransferStoreLocation {
    val onPump = AtomicInteger()

    override fun invoke(scope: ScopeKey): TransferStoreLocation {
        if (PumpDispatcher.isCurrent) onPump.incrementAndGet()
        return delegate(scope)
    }
}

/** A submitted test transfer: its handle and operation, which the test holds. */
internal class Submitted(
    val id: TransferId,
    val handle: TransferHandle<S3UploadResult>,
    val operation: S3Operation<S3UploadResult>
) {
    /** The tag of its [attempt]-th attempt. */
    fun tag(attempt: Int = 1) = AttemptTag(id, 0, attempt)
}

/** A 100-byte PutObject of [key] in [photos]. */
internal fun testPut(key: String = "public/test.txt") = AttemptRequest.Put(
    PutRequest(ObjectTarget(photos, key, accelerate = false), "text/plain", emptyMap(), null, 100),
    UploadBody.FileRegion(File("/dev/null"), 0, 99)
)

/** A first GetObject of all of [key] in [photos], into [sink], one that keeps nothing unless a test passes its own. */
internal fun testGet(key: String = "public/test.txt", sink: DownloadSink = DiscardingSink, from: Long = 0) =
    AttemptRequest.Get(
        GetRequest(ObjectTarget(photos, key, accelerate = false), null, null),
        sink,
        from = from,
        expected = 100,
        wholeObject = true
    )

/** A sink that keeps nothing. */
internal object DiscardingSink : DownloadSink {
    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

    override fun truncate(size: Long) = Unit

    override fun force() = Unit
}

/** An uploadFile record of transfer [id] in [status], as a machine gives it, before the coordinator dates it. */
internal fun uploadRecord(id: TransferId, status: TransferStatus, uploadId: String? = null) = TransferRecord(
    id = id,
    revision = 0,
    sequence = 0,
    kind = TransferKind.UPLOAD_FILE,
    status = status,
    key = "public/test.txt",
    createdAtMs = 0,
    updatedAtMs = 0,
    uploadId = uploadId
)

/** A file download's record of transfer [id] into [local], its partial file [partialName] beside it. */
internal fun downloadRecord(id: TransferId, local: File, partialName: String) = TransferRecord(
    id = id,
    revision = 0,
    sequence = 0,
    kind = TransferKind.DOWNLOAD_FILE,
    status = TransferStatus.IN_PROGRESS,
    key = "public/test.txt",
    createdAtMs = 0,
    updatedAtMs = 0,
    localPath = local,
    partialName = partialName
)

/**
 * A machine that answers each event with what [script] returns for it, and records each; it is finished, absorbing
 * every event, once its script has returned a Finish, and with [stages] it wants its staging until then. It awaits a
 * stopped attempt's result while [awaits] says so. It checks that it runs on its coordinator's pump.
 */
internal class ScriptedMachine(
    val id: TransferId = TransferId.random(),
    private val stages: Boolean = false,
    private val awaits: (AttemptTag) -> Boolean = { true },
    private val script: (TransferEvent) -> List<TransferAction>
) : TransferMachine {
    /** Every event it was given, oldest first; read once the coordinator is quiet. */
    val events = CopyOnWriteArrayList<TransferEvent>()

    private var state = S3TransferState.IN_PROGRESS

    override val progress: S3TransferProgress
        get() {
            PumpDispatcher.checkCurrent()
            return S3TransferProgress(0, 100, state)
        }

    override val deadline: Long?
        get() = null

    override val wantsStaging: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            return stages && state == S3TransferState.IN_PROGRESS
        }

    override fun awaitsStop(tag: AttemptTag): Boolean {
        PumpDispatcher.checkCurrent()
        return awaits(tag)
    }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        events += event
        if (state != S3TransferState.IN_PROGRESS) return emptyList()
        val actions = script(event)
        actions.filterIsInstance<TransferAction.Finish>().firstOrNull()?.let { finish ->
            state = when (val outcome = finish.outcome) {
                is Result.Success -> S3TransferState.COMPLETED
                is Result.Failure ->
                    S3TransferState.CANCELLED.takeIf { outcome.error is AmplifyS3CancelledException }
                        ?: S3TransferState.FAILED
            }
        }
        return actions
    }

    // Its only state is its script's, which tests share on purpose.
    override fun deepCopy(): TransferMachine = this
}
