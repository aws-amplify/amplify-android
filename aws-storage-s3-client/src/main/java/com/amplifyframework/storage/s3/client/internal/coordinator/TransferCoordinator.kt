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

import androidx.work.ExistingWorkPolicy
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferControl
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientLifecycle
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.Hash16
import com.amplifyframework.storage.s3.client.internal.registry.ScopeCoordinator
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.internal.work.HoldAnswer
import com.amplifyframework.storage.s3.client.internal.work.HoldOutcome
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Drives one scope's transfers: every upload and download of one bucket and region in the process, from every client.
 * Its runtime's registry builds it, lock-only, on first use, and it lives for the process (D39).
 * - **One inbox.** Every input arrives through the inbox, and one pump applies each in order, then settles: `apply`
 *   never suspends, does no I/O and runs no app code but the app's log sinks, whose throws it drops, so transfers
 *   change only in inbox order. A bug in an input fails that input's transfer, never the pump.
 * - **Effects.** Work that suspends runs off the pump as a tracked effect, from immutable inputs, and reports exactly
 *   once, even when cancelled before it starts. A finished transfer's attempts and cancellable effects are cancelled,
 *   their results stale; its file changes and aborts run to their end.
 * - **Writes.** `apply` queues every store write on the writer, in order; a terminal result reaches its handle only
 *   once the transfer's last write is acknowledged (T3), and a taken result's record is then deleted (D35).
 * - **The run gate (§5.8).** No request starts while the gate is closed: a data request's slot isn't granted, and a
 *   control request or an abort waits, its transfer shown `WAITING`; one in flight runs on, unless the network has
 *   been blocked for 2 s without a break, which cuts every attempt in flight but a CreateMultipartUpload short as an
 *   uncounted interruption, its transfer shown `WAITING` from the cut. Each attempt keeps the gate it started under,
 *   so a failure with no response counts only if it ran wholly visible on a usable network (G1, G2), and its transfer
 *   hears how the gate changes under it, for its watchdog (§5.19).
 * - **Slots (D45).** At most four slots are held across the scope's transfers, one per running data request; a free
 *   slot goes to the transfer that wants one and holds fewest, then to the earliest submitted. A grant its machine
 *   doesn't use is offered to the transfer's next want; one that takes it for none of its wants, or asks again in a
 *   grant's step, stops the granting until the next input unless it finished in that step, as Swift's per-upload grant
 *   does. A stopped or cancelled upload gives its slot up at once, though its request may run on until its effect ends
 *   (MC 23); a download only once its effect has ended (G10).
 * - **The wake (§5.19).** One coroutine sleeps until the earliest deadline, re-armed only when a step moves it
 *   earlier; its tick gives `Due` to every transfer whose deadline has passed and sends each abort whose backoff is
 *   over, then finds the next with one scan.
 * - **Aborts (T4).** At most one per upload ID at a time, its retries included, each on its own budget, as any request
 *   (D41). A failed or cancelled multipart upload's record keeps its upload ID until the abort of its own upload ends:
 *   S3's not found clears it, as an abort does, and so does its `AccessDenied`, which a later try would meet too; any
 *   other failure the policy gives up on leaves it for startup cleanup. A cancel withdraws the Create its transfer
 *   parked, and a control request the transfer sends after its cancel isn't held for the gate: either ends
 *   interrupted, unsent. A rebuilt upload ended unbound has its abort wait for a context, as in Swift.
 * - **The hold (§5.9).** While a persisted transfer is runnable, or one that isn't while the process is known not to
 *   be visible, its hold machine keeps the scope's hold work enqueued, and each run attached here holds the process
 *   until nothing has been runnable for 5 s; from API 31 a run grants only while job-backed (§5.8). At a stop of one,
 *   each transfer saves what it holds, as a file download's checkpoint does, a cut attempt's bytes included. One
 *   rebuilt from the store that waits for a client's context counts only in a run's first 10 s, its bind wait
 *   (§5.10): at the wait's end, with nothing else runnable, the run is let go to retry, or idle once each that waits
 *   was last saved more than 7 days ago, and a run whose store file can't be read retries at once; one let go after
 *   the 5 s retries too while such transfers wait (D44). A persisted transfer starts once WorkManager is found, or
 *   found not needed in a process its workers don't run in; in WorkManager's own process, one that can't be had fails
 *   it before it writes or sends anything (D53), and a hold query before WorkManager is found that can't have it
 *   warns only at its re-query 30 s later. While visibility rests on the importance alone, work waits with no grant,
 *   or a run here with no network is attached in a hidden process, it has the importance read every 30 s, since
 *   neither an FGS nor a job's start or end has a callback. A finished transfer isn't runnable, so no hold waits for
 *   the abort it leaves: one the process doesn't outlive leaves the upload ID in the record it saved, for startup
 *   cleanup.
 * - **Staging (G9).** Only the scope's lock holder stages uploadData's bytes. A persisted transfer's bytes wait for the
 *   store's load, then go to the staging effect if the store holds its file; else they stay in memory, which
 *   `StageSkipped` tells the machine at the settle, as it tells one that isn't persisted. A staging its machine no
 *   longer wants is cancelled, and a staged file that reaches no machine is deleted, in order with the writes. A
 *   staging isn't an attempt: the gate doesn't hold it, a block doesn't cut it, and its transfer hears the gate's
 *   changes only once an attempt of its upload runs.
 * - **Users (§5.16).** A transfer holds a user of its client's context from its submit, or a rebuilt one's bind, until
 *   its delivery. Each effect it launches that carries the context or its transport, sent, unsent or cut short, holds
 *   one of its own from its launch until its result is applied; its staging, which carries neither, holds none, as
 *   Swift's stageData. Each upload ID's abort holds one from its request until its last try is answered, through its
 *   parks and backoffs, each try with one more. So a closed client's SDK clients close only once its last transfer is
 *   delivered, its last such effect has ended and its last abort is done. Binding skips a closed context, and each
 *   settle closes the context, if still held, of a client the GC collected (D36).
 * - **Reattach (§5.17).** The first need for the store loads it, once per store epoch: a warm start, a persisted
 *   submit, a list or a hold run. Each unfinished record no transfer here has is rebuilt into its machine, an
 *   uploadData's of its staged copy in the staging directory the load reads off the pump, with no handle, and waits for
 *   a client's context, which it then keeps with one of its users until its delivery: the first one bound here, else
 *   the first registered, whose user it can take, never a closed or collected one (§5.10). One saved paused whose bind
 *   would save and send nothing takes one only at its resume, as Swift's takes one at its first request; a resume of
 *   one shown paused, and each pause or resume after it, waits for that bind; a cancel goes through at once, drops what
 *   is held and holds nothing after it, so a download it ends takes no context while its partial is deleted. A record
 *   no machine can go on from is saved failed, its upload ID kept for its abort, and an uploadData's staged copy then
 *   deleted; it and each finished record no handle got are kept for listTransfers, but one of a kind this version
 *   doesn't know, which no list shows, up to the 1,000 this process's untaken results count toward too, holding no
 *   user. A transfer taken in before the load's records were applied is never rebuilt, and a store out of reach is
 *   read again at the next need.
 * - **listTransfers (D37, §5.17).** A call binds its client, waits for WorkManager's answer as a persisted submit does,
 *   then for the store's load, and lists each persisted transfer whose key is known, oldest first, with its live
 *   operation or a new one onto its handle, which a rebuilt one gets at its first listing. A finished one whose result
 *   no call has taken, this process's or one the load kept, is offered to one call, and delivered only once that call
 *   returns, so a cancelled caller hands out nothing; its record is then settled as a result() call's is. This
 *   process's are kept with their final snapshots in place of their machines, holding neither a user nor a context;
 *   past 1,000 kept in all, one no result() call can take waits in the store alone, once its abort, if any, has ended.
 *   A store out of reach fails the call; a refused one lists this process's transfers.
 * - **Startup cleanup (§5.18).** As its store's records are applied, what had not run for 7 days fails rather than
 *   being rebuilt; once a client's context is available, as at a client's warm start, it settles the rest of what
 *   earlier launches left, and again every 24 h of process life while the store has records ([StartupCleanup]). A
 *   hold run with no client leaves that to a later bind, and holds for none of it. At most
 *   [StartupCleanup.ABORT_LIMIT] aborts are in flight, a transfer's own and the cleanup's alike; each of the
 *   cleanup's holds a user of its context from its queueing until its last try is answered, so one whose client
 *   closed or was collected before its launch is still sent with it, as in Swift.
 * - Its state is the pump's alone: nothing but the inbox reaches it. Its logs name the scope by `hash16` and transfers
 *   by ID, never a key or a path.
 */
internal class TransferCoordinator(
    val scope: ScopeKey,
    private val environment: EngineEnvironment,
    /** Closes the held context of each client the GC collected without close() since its last call; non-blocking. */
    private val closeCollected: () -> Unit = {},
    /** The contexts registered for the scope, read lock-only: a rebuilt transfer's fallback after the bound ones. */
    private val registered: () -> List<ServiceContext>
) : ScopeCoordinator,
    GateListener {
    val hash16: Hash16 = scope.hash16

    // Guarded in the environment: a sink that throws loses its log, never the pump, the writer or the store.
    private val logger: Logger = environment.logger
    private val clock = environment.clock
    private val inbox = Channel<CoordinatorInput>(Channel.UNLIMITED)

    /** Where its handles send their commands and delivery notices: `trySend` alone, so safe under a handle's lock. */
    val control: TransferControl = object : TransferControl {
        override fun send(id: TransferId, command: TransferCommand) {
            inbox.trySend(CoordinatorInput.Command(id, command))
        }

        override fun taken(id: TransferId) {
            inbox.trySend(CoordinatorInput.ResultTaken(id))
        }
    }

    private val downloadFiles = environment.downloadFiles
    private val io = environment.dispatchers.io
    private val writerLane = io.limitedParallelism(1)
    private val blockingIo = io.limitedParallelism(1)

    // Every coroutine catches its own failures, so this only logs one that escaped, which would be a bug.
    private val lost = CoroutineExceptionHandler { _, error ->
        logger.warn { "Transfer coordinator $hash16 lost a coroutine to ${error.javaClass.name}." }
    }

    // Its own context: nothing of the first caller's, whose thread built it, is inherited.
    private val pumpScope = CoroutineScope(
        SupervisorJob() + PumpDispatcher(environment.dispatchers.default.limitedParallelism(1)) +
            CoroutineName("amplify-s3-$hash16") + lost
    )
    private val writerScope =
        CoroutineScope(SupervisorJob() + writerLane + CoroutineName("amplify-s3-$hash16-writer") + lost)
    private val releases = environment.releaseQueues()

    // Read only off the pump, by the staging effect, the store's load, the cleanup's listing and sweep, and the
    // writer's delete of a stale record's copy: the first read creates the app's directory.
    private val stagingDirectory: () -> File = { environment.locations(scope).stagingDirectory }
    private val writer = StoreWriter(
        store = environment.stores(scope, writerLane),
        scope = writerScope,
        hash16 = hash16,
        logger = logger,
        acknowledge = { inbox.trySend(CoordinatorInput.Persisted(it)) },
        loaded = { epoch, result -> inbox.trySend(CoordinatorInput.Loaded(epoch, result)) },
        stagingDirectory = stagingDirectory,
        reread = { run, result -> inbox.trySend(CoordinatorInput.CleanupRead(run, result)) },
        storeExists = { environment.storeExists(scope) }
    )

    // The pump's state, which only the pump reads or writes.
    private val entries = LinkedHashMap<TransferId, TransferEntry>()
    private val effects = HashMap<EffectId, RunningEffect>()
    private val bound = mutableListOf<WeakReference<ServiceContext>>()
    private val barriers = ArrayDeque<PendingBarrier>()

    // Each upload ID's abort until it clears or the policy fails it: sent, parked, or backing off (T4).
    private val aborts = HashMap<String, AbortRun>()

    // Unbound rebuilt uploads' aborts, which wait for a context past their end (Swift's ContextWait.outlivesTransfer).
    private val abortsAwaitingContext = LinkedHashMap<String, AbortRequest>()

    // The abort effects running, which at most ABORT_LIMIT may be, a transfer's own and the cleanup's alike (§5.18).
    private var abortsRunning = 0
    private var reattach: Reattach = Reattach.Idle

    // Finished transfers no handle got, of earlier launches or failed by reattach, kept for listTransfers.
    private val undelivered = LinkedHashMap<TransferId, UndeliveredTransfer>()

    // The transfers taken in before a load's records were applied, whose records a load after a failed one may hold:
    // never rebuilt, though one may have finished and gone meanwhile (§5.17 step 3, SW-C6).
    private val takenInBeforeLoad = HashSet<TransferId>()

    // The transfers rebuilt from the store that wait for a client's context (§5.10), in load order.
    private val unbound = LinkedHashSet<TransferId>()
    private var storeEpoch = 0
    private var lastEffect = 0L
    private var lastSequence = 0L
    private var lastWrite = 0L
    private var lastAcknowledged = 0L
    private var pendingWrites = 0

    // The transfer the input being applied is of, which a defect fails.
    private var current: TransferId? = null

    // The engine policy's state: the gate, the slots, the wake and the release poll.
    private val retry = environment.retryPolicy
    private var gate: RunGate = environment.monitors.gate

    // The effects of running data attempts, which hold a slot each, with their transfers.
    private val slotHolds = HashMap<EffectId, TransferEntry>()

    // The transfers that want a slot, so a grant reads only them.
    private val slotWanters = LinkedHashSet<TransferEntry>()

    // The slot being granted, until its attempt starts in the grant's step, or it lapses.
    private var grant: PendingGrant? = null

    // Aborts waiting for the gate or a free place, each run with the user it holds; whether a transfer's control
    // request waits for the gate.
    private val parkedAborts = ArrayDeque<AbortRun>()
    private var hasParked = false

    // The earliest deadline seen since the wake was last armed: the dirty flag that arms it, never a scan.
    private var wakeCandidate: Long? = null
    private val wake = Wake(pumpScope, environment.dispatchers.wake, clock) { generation, now ->
        inbox.trySend(CoordinatorInput.Tick(generation, now))
    }

    // The 10 s release poll's next deadline, while a transfer that isn't persisted runs (D36).
    private var releasePollAt: Long? = null
    private var unpersistedRunning = 0

    // When a block of the network that hasn't broken since it began cuts the attempts in flight short; null unblocked.
    private var blockCutAt: Long? = null

    // The hold (§5.9): its machine, the runnable transfers it counts, and whether this process may hold at all.
    private val holds = environment.holds
    private val hold = HoldControl(HoldHost(), keepsHold = holds != null)
    private var persistedRunnable = 0
    private var unpersistedRunnable = 0
    private var workersHere = true
    private var loggedHoldFailure = false

    // The rebuilt transfers that wait, runnable, for a client's context, which count for the hold only during a run's
    // bind wait; and that wait's end, 10 s after the latest run's attach (§5.10 step 6).
    private var waitingForContext = 0
    private var bindWaitEnds: Long? = null
    private var loggedBindWait = false

    // Runs whose attach is in the inbox, which a shutdown that drops it lets go too: any thread adds, the pump removes.
    private val attaching: MutableSet<HoldRun> = ConcurrentHashMap.newKeySet()

    // D53: whether WorkManager was found, or this process holds nothing so needs none; the persisted submits waiting
    // for that answer, in order; and whether a probe for it is out.
    private var workManagerChecked = false
    private val awaitingWorkManager = LinkedHashMap<TransferId, AwaitingSubmit>()
    private var probing = false

    // The 30 s importance poll's next deadline (§5.8).
    private var importancePollAt: Long? = null

    // The transfers told at the next settle that their bytes stay in memory (G9).
    private val stageSkips = ArrayDeque<TransferEntry>()

    // listTransfers (§5.17): each call's token, any thread taking one; then, the pump's, the calls waiting for
    // WorkManager's answer or the store's load, the finished transfers each reply offered until its call settles, and
    // this process's transfers whose results no call has taken, kept for a list once their aborts, if any, ended (D35).
    private val listTokens = AtomicLong()
    private val waitingLists = LinkedHashMap<Long, WaitingList>()
    private val offers = HashMap<Long, List<TransferId>>()
    private val untaken = LinkedHashSet<TransferId>()
    private var loggedRefusedList = false

    // Startup cleanup (§5.18), its next run's deadline, and the number of its last re-run's read.
    private val cleanup = StartupCleanup(CleanupHost())
    private var cleanupAt: Long? = null
    private var cleanupRun = 0

    init {
        pumpScope.launch {
            for (input in inbox) {
                // A halt drops what is still queued, even while the pump runs (§7 rule 6).
                ensureActive()
                try {
                    current = transferOf(input)
                    apply(input)
                } catch (e: Throwable) {
                    defect(input, e)
                } finally {
                    current = null
                }
                try {
                    settle()
                } catch (e: Throwable) {
                    defect(null, e)
                }
            }
        }
    }

    /**
     * Takes [request] in: non-blocking, so the transfer APIs call it under their locks, and the `Submit` reaches the
     * inbox before any command of its handle. It takes a user of the request's context, which the transfer holds until
     * its delivery, so the context's SDK clients outlive its client's close (§5.16). A closed context, or a coordinator
     * that stopped, fails the handle at once, and it returns false.
     */
    fun submit(request: TransferRequest): Boolean {
        // Admitted or failed closed, never lost: this one atomic step decides against a racing close. A rebuilt
        // transfer binds its context, so a collected client's is refused too (D36).
        val admitted = if (request.rebuilt == null) request.context.acquire() else request.context.acquireForBind()
        if (!admitted) {
            request.handle.refuse(ClientLifecycle.closedClient())
            return false
        }
        if (inbox.trySend(CoordinatorInput.Submit(request)).isSuccess) return true
        refuse(request, CoordinatorErrors.stopped())
        return false
    }

    /**
     * A client registered for the scope: its context can bind transfers no client submitted, as a listing client's does
     * (§4.7). Only a bind that binds something, an open context not bound here yet or a rebuilt transfer that can run
     * once bound, is a runnable transition (§5.9). Lock-safe.
     */
    override fun bind(context: ServiceContext) {
        inbox.trySend(CoordinatorInput.Bind(context))
    }

    /**
     * A client was built for the scope, whose store file exists, as its runtime's warm start found (§5.4): loads the
     * store, so transfers of an earlier launch resume and startup cleanup runs with a client's context (§5.18).
     * Lock-safe.
     */
    fun warmStart() {
        inbox.trySend(CoordinatorInput.WarmStart)
    }

    /** The process's grant changed, as its monitor posts each change (§5.8). Lock-safe. */
    override fun grant(state: GrantState) {
        inbox.trySend(CoordinatorInput.Grant(state))
    }

    /** The process's default network changed, as its monitor posts each change (§5.8). Lock-safe. */
    override fun network(state: NetworkState) {
        inbox.trySend(CoordinatorInput.Network(state))
    }

    /** A run of the scope's hold work started: false only once the coordinator has stopped. Lock-safe. */
    fun attachHold(run: HoldRun): Boolean {
        // Known before it is sent, so a shutdown that drops the attach still lets the run go.
        attaching += run
        if (inbox.trySend(CoordinatorInput.HoldAttached(run)).isSuccess) return true
        attaching -= run
        return false
    }

    /**
     * [run] ended, [stopped] by WorkManager, [retried], or [cancelled] otherwise; non-suspending, so a stopped worker's
     * `finally` can call it.
     */
    fun detachHold(run: HoldRun, stopped: Boolean, retried: Boolean, stopReason: Int?, cancelled: Boolean = false) {
        inbox.trySend(CoordinatorInput.HoldDetached(run, stopped, retried, cancelled, stopReason))
    }

    /**
     * The scope's transfers for a listTransfers call of [context]'s client (D37), once WorkManager has answered and the
     * store's load is applied, or what fails the call. The finished ones are handed out in two phases: offered with the
     * reply, then taken as this returns, its last step in the caller's own context, so a caller cancelled before it
     * returns hands out nothing, and they stay for the next call. Lists nothing once the coordinator has stopped, as
     * Swift's does.
     */
    suspend fun listTransfers(context: ServiceContext): Result<List<S3Transfer>, AmplifyS3Exception> {
        val token = listTokens.incrementAndGet()
        val reply = CompletableDeferred<Result<List<S3Transfer>, AmplifyS3Exception>>()
        if (!inbox.trySend(CoordinatorInput.ListTransfers(token, context, reply)).isSuccess) {
            return Result.Success(emptyList())
        }
        return awaitAndSettle(reply, pumpScope.coroutineContext.job, Result.Success(emptyList())) { taken ->
            inbox.trySend(CoordinatorInput.ListSettled(token, taken))
        }
    }

    /** A tick as the wake sends one: a test seam, so a test can send a late or a stale one. */
    fun tick(generation: Long, now: Long) {
        inbox.trySend(CoordinatorInput.Tick(generation, now))
    }

    /**
     * Returns once every input sent before it is applied and every write queued before it acknowledged, or once the
     * coordinator has stopped; tests.
     */
    suspend fun quiesce() {
        val done = CompletableDeferred<Unit>()
        if (!inbox.trySend(CoordinatorInput.Barrier(done)).isSuccess) return
        // A stop drops a queued barrier, and leaves an applied one waiting for acknowledgements that never come.
        select {
            done.onAwait {}
            pumpScope.coroutineContext.job.onJoin {}
        }
    }

    /** What the coordinator holds once every input sent before it is applied; throws once it has stopped; tests. */
    suspend fun snapshot(): CoordinatorSnapshot {
        val reply = CompletableDeferred<CoordinatorSnapshot>()
        check(inbox.trySend(CoordinatorInput.Snapshot(reply)).isSuccess) { STOPPED }
        return select {
            reply.onAwait { it }
            pumpScope.coroutineContext.job.onJoin { error(STOPPED) }
        }
    }

    /**
     * Stops for good: no more inputs, effects cancelled, queued writes and pending deletes done, the store closed,
     * every hold run let go to retry, attached or with its attach still queued, and the users of the cleanup's queued
     * aborts given back.
     */
    suspend fun shutdown() {
        inbox.close()
        pumpScope.coroutineContext.job.cancelAndJoin()
        // The pump has ended, so its state is this coroutine's to read.
        hold.abandon()
        attaching.forEach { it.outcome.complete(HoldOutcome.RETRY) }
        cleanup.releaseQueued()
        writer.close()
    }

    /**
     * Stops at once, as a process death does, without suspending: from its return no other input is applied, no queued
     * write made, and every effect is cancelled; an input or a store call already under way runs to its end.
     * [awaitHalt] then waits for them to end; tests.
     */
    fun halt() {
        // Closed first, so a racing submit is refused rather than dropped; the pump's loop has nothing after it.
        inbox.close()
        pumpScope.coroutineContext.job.cancel()
        writer.halt()
    }

    /**
     * Once [halt]ed: returns when the pump, the effects and the writer have ended and the store let go of its file, the
     * cleanup's queued aborts having given back their users.
     */
    suspend fun awaitHalt() {
        pumpScope.coroutineContext.job.join()
        // The pump has ended, so its state is this coroutine's to read.
        cleanup.releaseQueued()
        writer.awaitHalt()
    }

    // A submit's transfer is its own only once it is known not to be a duplicate's: see submitNow.
    private fun transferOf(input: CoordinatorInput): TransferId? = when (input) {
        is CoordinatorInput.Command -> input.id
        is CoordinatorInput.ResultTaken -> input.id
        is CoordinatorInput.Effect -> effects[input.id]?.owner
        is CoordinatorInput.Progress -> input.tag.transfer
        is CoordinatorInput.Persisted -> input.token.transfer
        is CoordinatorInput.Released -> input.id
        // A tick's, a load's, a bind's and a list's steps each guard their own transfer; the hold's inputs fail
        // transfers only through guarded steps.
        is CoordinatorInput.Submit, is CoordinatorInput.Bind, CoordinatorInput.WarmStart, is CoordinatorInput.Loaded,
        is CoordinatorInput.CleanupRead, is CoordinatorInput.ListTransfers, is CoordinatorInput.ListSettled,
        is CoordinatorInput.Tick, is CoordinatorInput.Grant, is CoordinatorInput.Network, is CoordinatorInput.Barrier,
        is CoordinatorInput.Snapshot, is CoordinatorInput.HoldAttached, is CoordinatorInput.HoldDetached,
        is CoordinatorInput.WorkOp -> null
    }

    private fun apply(input: CoordinatorInput) {
        PumpDispatcher.checkCurrent()
        when (input) {
            // Its client's context, bound, binds the transfers rebuilt from the store that wait for one.
            is CoordinatorInput.Submit -> {
                submitNow(input.request)
                // A bind's defect is no fault of the transfer just taken in.
                current = null
                bindRebuilt()
                // The cleanup's work is no transfer's, so a defect in it fails none.
                current = null
                startCleanupIfDue()
            }
            is CoordinatorInput.Bind -> bindClient(input.context)
            CoordinatorInput.WarmStart -> warmStarted()
            is CoordinatorInput.Loaded -> loaded(input.epoch, input.result)
            is CoordinatorInput.CleanupRead -> if (input.run == cleanupRun) {
                cleanup.read(input.result)
                startCleanupIfDue()
            }
            is CoordinatorInput.ListTransfers -> listRequested(input)
            is CoordinatorInput.ListSettled -> listSettled(input.token, input.taken)
            is CoordinatorInput.Command -> commanded(input.id, input.command)
            is CoordinatorInput.ResultTaken -> taken(input.id)
            is CoordinatorInput.Effect -> effectEnded(input.id, input.outcome)
            is CoordinatorInput.Progress -> progressed(input.tag, input.counter)
            is CoordinatorInput.Persisted -> acknowledged(input.token)
            is CoordinatorInput.Released -> released(input.id)
            is CoordinatorInput.Tick -> ticked(input.generation, input.now)
            // settle() starts what the gate held back once it is open.
            is CoordinatorInput.Grant -> granted(input.state)
            is CoordinatorInput.Network -> regate(gate.with(input.state))
            is CoordinatorInput.HoldAttached -> {
                attaching -= input.run
                // A run's bind wait counts from its attach, the load it triggers included, as Swift's bound counts
                // from the call's start.
                if (!hold.isAttached(input.run)) bindWaitEnds = clock.now().plusSaturating(BIND_WAIT)
                hold.attached(input.run)
                // A run reattaches the store's transfers, once per store epoch, which starts the gate's monitors.
                needStore()
            }
            is CoordinatorInput.HoldDetached -> {
                if (input.stopped) {
                    logger.debug {
                        val reason = input.stopReason?.let { " for reason $it" }.orEmpty()
                        "Transfer coordinator $hash16: WorkManager stopped a hold run$reason."
                    }
                }
                if (input.cancelled) {
                    logger.warn {
                        "Transfer coordinator $hash16: a hold run was cancelled without a stop; it asks WorkManager " +
                            "about its work."
                    }
                }
                val stoppedHere = input.stopped && hold.isAttached(input.run)
                hold.detached(input.run, input.stopped, input.retried, input.cancelled, ::holdWanted)
                if (stoppedHere) holdStopped()
            }
            is CoordinatorInput.WorkOp -> hold.workOp(input.token, input.failure)
            is CoordinatorInput.Barrier -> barriers.addLast(PendingBarrier(lastWrite, input.done))
            is CoordinatorInput.Snapshot -> {
                val snapshot = snapshotNow()
                later { input.reply.complete(snapshot) }
            }
        }
    }

    // After every input, in §5.5's order: the stagings that keep their bytes in memory, what the open gate held back
    // and the free slots; the polls, the bind wait and the hold's decision, whose deadlines the wake then arms for; the
    // release queue and the collected clients; the lists whose waits are over; then the barriers, so a quiesce sees
    // every list it could answer answered.
    private fun settle() {
        PumpDispatcher.checkCurrent()
        answerStageSkips()
        if (gate.isOpen) {
            launchParked()
            launchAborts()
            grantSlots()
        }
        keepReleasePoll()
        keepImportancePoll()
        keepBindWait()
        hold.settle(holdWanted())
        armWake()
        releases.poll().forEach { inbox.trySend(CoordinatorInput.Released(it)) }
        // A client the GC collected without close() has its context, if still held, closed as close() closes it, at the
        // release poll's cadence (D36).
        closeCollected()
        answerLists()
        releaseBarriers()
    }

    // A client was built for the scope: its store loads, and WorkManager is asked for early, quietly, which initialises
    // it on demand, so force-stopped work is rescheduled (D50).
    private fun warmStarted() {
        needStore()
        if (holds != null && !workManagerChecked) probeWorkManager(quiet = true)
    }

    // A registered or listing client's context binds the rebuilt transfers waiting for one (§5.10). Only a bind that
    // binds something is a runnable transition: a context new here, or a rebuilt transfer that can run once bound,
    // whose bind raises its own. One bound already binds nothing, so it leaves the app's cancel of the hold work
    // standing (D53), unless the load a list needs then binds a rebuilt transfer that can run.
    // A due cleanup starts then, before a list hands anything out, so a stale result goes rather than being listed.
    private fun bindClient(context: ServiceContext) {
        if (bindNow(context)) hold.transition()
        bindRebuilt()
        startCleanupIfDue()
    }

    private fun commanded(id: TransferId, command: TransferCommand) {
        // A transfer waiting for WorkManager's answer hears its commands, in order, once its machine starts.
        awaitingWorkManager[id]?.let { awaiting ->
            awaiting.commands += command
            return
        }
        val entry = entries[id]
        if (entry != null && holdsUntilBound(entry, command)) {
            entry.heldCommands += command
            // Bound now if one is available, as Swift's at its first request; only a throwing step fails its transfer.
            current = null
            bindRebuilt()
            return
        }
        // A cancel drops what is held at once.
        if (command == TransferCommand.CANCEL) entry?.heldCommands?.clear()
        entry?.let { commanded(it, command) }
        if (command == TransferCommand.RESUME) hold.transition()
    }

    // A rebuilt transfer waiting for a client's context holds a resume while shown paused, whose request would have no
    // transport, and each pause or resume after it, which its machine hears in order once bound (§5.10); a cancel goes
    // through at once, as in Swift, dropping what is held, and nothing is held after it.
    private fun holdsUntilBound(entry: TransferEntry, command: TransferCommand): Boolean {
        if (entry.context != null || entry.outcome != null || entry.cancelRequested) return false
        if (command == TransferCommand.CANCEL) return false
        return entry.heldCommands.isNotEmpty() ||
            (command == TransferCommand.RESUME && entry.reported.state == S3TransferState.PAUSED)
    }

    // Through regate, as the network is, so attempts in flight hear it. Regained visibility is a runnable transition:
    // it ends an app's cancel of the hold work. The monitor's first read finding the process visible regains nothing.
    private fun granted(state: GrantState) {
        val was = gate.grant
        regate(gate.with(state))
        if (was.known && !was.visible && gate.grant.visible) hold.transition()
    }

    private fun submitNow(request: TransferRequest) {
        // The gate's monitors start with the first work, so building a coordinator reads nothing from the context.
        environment.monitors.start()
        if (request.id in entries || request.id in awaitingWorkManager) {
            logger.debug { "Transfer coordinator $hash16 refused transfer ${request.id.value}: its ID is in use." }
            refuse(request, CoordinatorErrors.duplicateTransfer())
            return
        }
        // A persisted transfer starts once WorkManager is found, or found not needed in a process its workers don't run
        // in; in WorkManager's own process, one that can't be had fails it before it writes, loads the store or sends
        // anything (D53).
        if (request.kind != null && holds != null && !workManagerChecked) {
            bindNow(request.context)
            awaitingWorkManager[request.id] = AwaitingSubmit(request, ++lastSequence, clock.wallNow())
            probeWorkManager()
            return
        }
        start(request, ++lastSequence, clock.wallNow())
    }

    // One probe at a time: a persisted submit or a list that comes while one is out waits for its answer.
    private fun probeWorkManager(quiet: Boolean = false) {
        if (probing) return
        probing = true
        launch(null, EffectRequest.ProbeWorkManager(checkNotNull(holds), quiet), io, user = null)
    }

    // WorkManager's answer: each waiting transfer starts and hears the commands its handle sent meanwhile, or, having
    // written and sent nothing, fails with the configuration error. A failure isn't kept, so the next need asks again;
    // a warm start's quiet probe that failed asks again at once for what waits on it, so its failure is logged (D53).
    private fun probed(outcome: EffectOutcome, quiet: Boolean) {
        probing = false
        val failure = when (outcome) {
            is EffectOutcome.WorkManagerProbed -> outcome.failure
            is EffectOutcome.Failed -> outcome.error
            else -> CoordinatorErrors.interrupted()
        }
        if (failure == null) workManagerChecked = true
        val waited = awaitingWorkManager.isNotEmpty() || waitingLists.values.any { it.awaitingWorkManager }
        if (failure != null && quiet && waited) {
            probeWorkManager()
            return
        }
        val waiting = awaitingWorkManager.values.toList()
        awaitingWorkManager.clear()
        waiting.forEach { awaiting ->
            val request = awaiting.request
            if (failure != null) {
                refuse(request, CoordinatorErrors.workManagerUnavailable(failure))
            } else {
                guarded(request.id, CoordinatorInput.Submit(request)) {
                    start(request, awaiting.sequence, awaiting.createdAtMs)
                    awaiting.commands.forEach { commanded(request.id, it) }
                }
            }
        }
        // A list waiting for the answer goes on to the store's load, or fails before it needs the store (§4.7).
        val lists = waitingLists.filterValues { it.awaitingWorkManager }
        lists.forEach { (token, list) ->
            if (failure != null) {
                waitingLists.remove(token)
                val refused = Result.Failure(CoordinatorErrors.workManagerUnavailableToList(failure))
                later { list.reply.complete(refused) }
            } else {
                list.awaitingWorkManager = false
            }
        }
        if (failure == null && lists.isNotEmpty()) needStore()
    }

    // Takes [request]'s transfer in, its place that of its submit, and its creation time too unless it was rebuilt, and
    // starts it: a runnable transition.
    private fun start(request: TransferRequest, sequence: Long, createdAtMs: Long) {
        current = request.id
        bindNow(request.context)
        // A rebuilt transfer goes on from its record: its creation, its submission order and its next revision.
        val rebuilt = request.rebuilt
        val entry = TransferEntry(
            id = request.id,
            kind = request.kind,
            machine = request.machine,
            handle = request.handle,
            context = request.context,
            sequence = sequence,
            createdAtMs = rebuilt?.createdAtMs ?: createdAtMs,
            reported = request.machine.progress
        )
        rebuilt?.let {
            entry.recordSequence = it.sequence
            entry.revision = it.revision
            entry.record = it
        }
        entry.ownedFile = request.machine.ownedFile
        entry.operation = releases.track(request.id, request.operation)
        entries[request.id] = entry
        // A load that reads the store after one that failed may hold its records, which it then spares.
        if (entry.persisted && reattach !is Reattach.Done && reattach !is Reattach.Refused) {
            takenInBeforeLoad += request.id
        }
        // The store loads before the first write of the first persisted transfer, which the writer then follows.
        if (entry.persisted) needStore() else unpersistedRunning += 1
        step(entry, if (rebuilt == null) TransferEvent.Start else TransferEvent.Bound(request.context))
        hold.transition()
    }

    // Returns whether [context] is new here and bindable, so its bind binds something.
    private fun bindNow(context: ServiceContext): Boolean {
        var known = false
        // Each weak reference read once; the cleared ones go, and so do the closed ones, which never bind again (D36).
        bound.removeAll { reference ->
            val held = reference.get()
            if (held === context) known = true
            held == null || !held.isBindable
        }
        if (known || !context.isBindable) return false
        bound += WeakReference(context)
        return true
    }

    // The contexts a rebuilt transfer may take, in §5.10's order: those bound here first, then those registered, none
    // closed or left by a collected client; it takes the first whose acquireForBind succeeds, as the user it holds.
    private fun availableContexts(): List<ServiceContext> {
        val first = bound.mapNotNull { it.get() }.filter { it.isBindable }
        return first + registered().filter { candidate -> candidate.isBindable && first.none { it === candidate } }
    }

    // Each transfer rebuilt from the store that wants a client's context takes the first available whose user it takes
    // (§5.10, §5.16), and keeps both until its delivery: it hears the commands held for it, in order, as a machine
    // waiting for its context, then `Bound`, and restarts unless paused. One that can run once bound is a runnable
    // transition, a paused one not (D53). Then each abort waiting for a context takes one, holding its own user.
    private fun bindRebuilt() {
        if (unbound.isEmpty() && abortsAwaitingContext.isEmpty()) return
        val candidates = ArrayDeque(availableContexts())
        var boundRunnable = false
        for (id in unbound.toList()) {
            val entry = entries[id]?.takeIf { it.outcome == null && it.context == null }
            if (entry == null) {
                unbound -= id
                continue
            }
            // Its machine's getter under its guard: a throw fails only it, whose end drops it from unbound.
            var wants = false
            guarded(entry) { wants = wantsContext(entry) }
            if (!wants) continue
            val context = takeUser(candidates) ?: break
            unbound -= id
            guarded(entry) {
                entry.context = context
                entry.holdsUser = true
                val held = entry.heldCommands.toList()
                entry.heldCommands.clear()
                held.forEach { commanded(entry, it) }
                step(entry, TransferEvent.Bound(context))
                if (entry.holdCount != HoldCount.NONE) boundRunnable = true
            }
        }
        if (boundRunnable) hold.transition()
        for ((uploadId, request) in abortsAwaitingContext.toList()) {
            val context = takeUser(candidates) ?: break
            // Each apart: one whose start throws has given back its user and still waits, and the next still goes.
            try {
                startAbort(request, context, user = context)
                abortsAwaitingContext -= uploadId
            } catch (e: Throwable) {
                defect(null, e)
            }
        }
    }

    // Wanted now unless no command is held and its machine wants none yet, as one saved paused or one ending doesn't.
    private fun wantsContext(entry: TransferEntry): Boolean = entry.heldCommands.isNotEmpty() ||
        entry.machine.wantsContext

    // The first of [candidates] whose user acquireForBind takes; one that refuses, closed or collected since it was
    // read, goes, never asked again.
    private fun takeUser(candidates: ArrayDeque<ServiceContext>): ServiceContext? {
        while (true) {
            val context = candidates.firstOrNull() ?: return null
            if (context.acquireForBind()) return context
            candidates.removeFirst()
        }
    }

    // Gives [event] to the machine at [now] and carries out what it returns, in order; a finished transfer absorbs it
    // (T2). Its deadline is read after, and arms the wake only if it is earlier than the one the wake is armed for.
    private fun step(entry: TransferEntry, event: TransferEvent, now: Long = clock.now()) {
        if (entry.outcome != null) return
        val actions = entry.machine.transition(event, MachineContext(now, clock.wallNow(), retry))
        carryOutStep(entry, actions, dueAt = now.takeIf { event == TransferEvent.Due })
    }

    // What [entry]'s machine returned, carried out in order; then, unless it finished, its handle, the hold's count and
    // its deadline, which the wake doesn't serve while at or before [dueAt], the `Due` it was last given (§5.19).
    private fun carryOutStep(entry: TransferEntry, actions: List<TransferAction>, dueAt: Long?) {
        // Read while the machine is sound, so the file stays known if the machine breaks later.
        entry.ownedFile = entry.machine.ownedFile
        actions.forEach { carryOut(entry, it) }
        if (entry.outcome == null) {
            forgetEndedStops(entry)
            stopUnwantedStaging(entry)
            publish(entry)
            countRunnable(entry)
            entry.deadline = entry.machine.deadline
            entry.dueAt = dueAt
            note(entry.activeDeadline)
        } else if (entry.unacknowledgedWrite == null) {
            deliver(entry)
        }
    }

    // WorkManager stopped a hold run attached here, and the process may be killed before its transfers write again:
    // each unfinished one's machine makes what it holds durable now (§5.9, §5.11), each step guarded apart. That is no
    // event, so a deadline a machine kept past its last Due still waits for its next one (§5.19).
    private fun holdStopped() {
        entries.values.filter { it.outcome == null }.forEach { entry ->
            guarded(entry) { carryOutStep(entry, entry.machine.holdStopped(), dueAt = entry.dueAt) }
        }
    }

    // A cancel then withdraws a Create the gate holds back, unsent, as Swift's cancelEffectsWaitingForContext drops
    // one; a Complete or HeadObject held before the cancel still runs, since it decides (§5.13).
    private fun commanded(entry: TransferEntry, command: TransferCommand) {
        step(entry, TransferEvent.Command(command))
        if (command != TransferCommand.CANCEL || entry.outcome != null) return
        entry.cancelRequested = true
        entry.parked.filterValues { it is AttemptRequest.Create }.keys.toList().forEach { stopAttempt(entry, it) }
    }

    // A stop its machine took as ended, at its 30 s, is forgotten: what it reports later is dropped (T6, 0bd41d251).
    private fun forgetEndedStops(entry: TransferEntry) {
        if (entry.attempts.values.none { it.stopping }) return
        entry.attempts.entries.removeAll { (tag, attempt) -> attempt.stopping && !entry.machine.awaitsStop(tag) }
    }

    // A changed snapshot only; a terminal one before Finish is the machine's bug, which publish refuses. A transfer its
    // machine shows moving bytes is WAITING, which its machine can't see, while its control request waits for the gate
    // and none of its attempts runs (§5.8 rule 1), or while every attempt it has in flight is cut short, however long
    // their effects take to end, such as a download's body read until its read timeout (spike S10).
    private fun publish(entry: TransferEntry) {
        val shown = entry.machine.progress
        val waits = (entry.parked.isNotEmpty() || entry.attempts.isNotEmpty()) &&
            entry.attempts.values.all { it.interruption != null }
        val progress = if (shown.state == S3TransferState.IN_PROGRESS && waits) {
            shown.copy(state = S3TransferState.WAITING)
        } else {
            shown
        }
        if (progress == entry.reported) return
        entry.reported = progress
        // One rebuilt from the store has no handle until its first listing makes it one.
        entry.handle?.publish(progress)
    }

    // The hold's counts (§5.9): an unfinished transfer its handle doesn't show paused is runnable, whatever it waits
    // for; one rebuilt from the store that waits for a client's context is counted apart, for the bind wait.
    private fun countRunnable(entry: TransferEntry) {
        val shown = entry.reported.state
        val runnable = entry.outcome == null &&
            (shown == S3TransferState.WAITING || shown == S3TransferState.IN_PROGRESS)
        val counted = when {
            !runnable -> HoldCount.NONE
            !entry.persisted -> HoldCount.UNPERSISTED
            entry.context == null -> HoldCount.WAITING_FOR_CONTEXT
            else -> HoldCount.PERSISTED
        }
        if (counted == entry.holdCount) return
        count(entry.holdCount, -1)
        count(counted, 1)
        entry.holdCount = counted
    }

    private fun count(counted: HoldCount, change: Int) {
        when (counted) {
            HoldCount.NONE -> Unit
            HoldCount.UNPERSISTED -> unpersistedRunnable += change
            HoldCount.PERSISTED -> persistedRunnable += change
            HoldCount.WAITING_FOR_CONTEXT -> waitingForContext += change
        }
    }

    private fun carryOut(entry: TransferEntry, action: TransferAction) {
        // After Finish only clean-up is carried out: no new work starts, and a write is the machine's bug.
        if (entry.outcome != null && !action.cleansUp) {
            check(action !is TransferAction.Persist && action !is TransferAction.PersistPart) {
                "Transfer ${entry.id.value} wrote after its Finish."
            }
            return
        }
        when (action) {
            is TransferAction.ResolveKey -> {
                val user = userFor(entry)
                launch(entry, EffectRequest.ResolveKey(action.path, user), io, user = user)
            }
            is TransferAction.Inspect ->
                launch(entry, EffectRequest.Inspect(action.file, environment.inspector), blockingIo, user = null)
            is TransferAction.CheckDestination -> launch(
                entry,
                EffectRequest.CheckDestination(action.destination, downloadFiles),
                blockingIo,
                user = null
            )
            is TransferAction.CheckFreeSpace ->
                launch(entry, EffectRequest.FreeSpace(action.directory, downloadFiles), blockingIo, user = null)
            is TransferAction.Stage -> stage(entry, action.source)
            is TransferAction.WantSlot -> {
                entry.slotWants.addLast(action.tag)
                entry.slotsAsked += 1
                slotWanters += entry
            }
            is TransferAction.StartAttempt -> startAttempt(entry, action.tag, action.request)
            is TransferAction.CancelAttempt -> cancelAttempt(entry, action.tag)
            is TransferAction.StopAttempt -> stopAttempt(entry, action.tag)
            is TransferAction.Checkpoint ->
                launch(entry, EffectRequest.Checkpoint(action.tag, action.sink, action.bytes), blockingIo, user = null)
            is TransferAction.Move -> launch(
                entry,
                EffectRequest.Move(action.partial, action.destination, downloadFiles),
                blockingIo,
                user = null
            )
            is TransferAction.DeletePartial ->
                launch(entry, EffectRequest.DeleteFile(action.file), blockingIo, user = null)
            is TransferAction.Persist -> persist(entry, action.record, action.reason, action.confirm)
            is TransferAction.PersistPart -> persistPart(entry, action.part)
            is TransferAction.Finish -> finish(entry, action.outcome)
            is TransferAction.AbortUpload -> abort(entry, action.request)
        }
    }

    // A data request runs only with the slot its grant's step gave it (D45), which only an open gate gives, and a control
    // request waits while the gate is closed (G1).
    private fun startAttempt(entry: TransferEntry, tag: AttemptTag, request: AttemptRequest) {
        check(tag.transfer == entry.id) { "Transfer ${entry.id.value} started an attempt of another transfer." }
        check(tag !in entry.attempts && tag !in entry.parked) {
            "Transfer ${entry.id.value} started an attempt that is running."
        }
        when {
            request.isDataRequest -> {
                val pending = grant
                check(pending != null && pending.entry === entry && pending.tag == tag) {
                    "Transfer ${entry.id.value} started a data request without its slot."
                }
                val effect = launchAttempt(entry, tag, request)
                grant = null
                slotHolds[effect] = entry
            }
            gate.isOpen -> launchAttempt(entry, tag, request)
            // A HeadObject a cancelled upload sends ends at once, unsent (§5.13).
            entry.cancelRequested -> launchUnsent(entry, tag, request)
            else -> {
                entry.parked[tag] = request
                hasParked = true
            }
        }
    }

    // Attempt [tag], stopped before it was sent: its effect never runs, and it reports once as interrupted.
    private fun launchUnsent(entry: TransferEntry, tag: AttemptTag, request: AttemptRequest) {
        launchAttempt(entry, tag, request, send = false)
        entry.attempts.getValue(tag).stopping = true
    }

    // Sends attempt [tag] now, under the gate it then keeps for its countability (G2); with [send] false it never sends,
    // and reports once as cancelled.
    private fun launchAttempt(
        entry: TransferEntry,
        tag: AttemptTag,
        request: AttemptRequest,
        send: Boolean = true
    ): EffectId {
        val counter = ProgressCounter(tag, request.payload) { inbox.trySend(CoordinatorInput.Progress(it.tag, it)) }
        val transport = environment.transports(checkNotNull(entry.context) { UNBOUND })
        val attempt = EffectRequest.Attempt(tag, request, transport, counter)
        val effect = launch(entry, attempt, io, run = send, user = userFor(entry))
        entry.attempts[tag] = AttemptState(effect, request, gate)
        return effect
    }

    // Its want, its wait for the gate or its run end, and whatever it reports later is stale (T5); an upload's slot is
    // free at once, a download's once its effect has ended.
    private fun cancelAttempt(entry: TransferEntry, tag: AttemptTag) {
        withdraw(entry, tag)
        entry.parked.remove(tag)
        val attempt = entry.attempts.remove(tag) ?: return
        if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
        cancel(attempt.effect)
    }

    // As a cancel, but its result still follows (T6, T7); one that waited for the gate ends interrupted, never sent.
    // One that only wanted its slot never started, so it is given up and reports nothing.
    private fun stopAttempt(entry: TransferEntry, tag: AttemptTag) {
        withdraw(entry, tag)
        entry.parked.remove(tag)?.let { request ->
            launchUnsent(entry, tag, request)
            return
        }
        val attempt = entry.attempts[tag] ?: return
        attempt.stopping = true
        if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
        cancel(attempt.effect)
    }

    // A want of a slot for [tag], given up before its grant.
    private fun withdraw(entry: TransferEntry, tag: AttemptTag) {
        if (entry.slotWants.remove(tag) && entry.slotWants.isEmpty()) slotWanters -= entry
    }

    // Only the scope's lock holder stages (G9): a persisted transfer's bytes wait for the store's load, which says
    // whether the store holds its file; one kept in memory, or out of reach, stages nothing, and nor does a transfer
    // that isn't persisted, which can't resume from a file.
    private fun stage(entry: TransferEntry, source: StagingSource) {
        check(entry.stageEffect == null && entry.pendingStage == null) {
            "Transfer ${entry.id.value} staged its bytes twice."
        }
        if (!entry.persisted) return skipStage(entry)
        if (reattach == Reattach.Idle) needStore()
        when (reattach) {
            is Reattach.Loading -> entry.pendingStage = source
            is Reattach.Done -> launchStage(entry, source)
            Reattach.Idle, is Reattach.Refused, is Reattach.OutOfReach -> skipStage(entry)
        }
    }

    // The store's load has answered: each staging that waited for it goes on, or keeps its bytes in memory.
    private fun resolvePendingStages() {
        entries.values.filter { it.pendingStage != null }.forEach { entry ->
            val source = checkNotNull(entry.pendingStage)
            entry.pendingStage = null
            if (entry.outcome != null) return@forEach
            if (reattach is Reattach.Done) guarded(entry) { launchStage(entry, source) } else skipStage(entry)
        }
    }

    // Writes the bytes to the transfer's own file in the scope's staging directory, off the pump (§5.15). It carries
    // neither the context nor its transport, so it holds no user, as Swift's stageData carries no context (§5.16).
    private fun launchStage(entry: TransferEntry, source: StagingSource) {
        val request = EffectRequest.Stage(source, entry.id.stagedFileName(), stagingDirectory, environment.stagingFiles)
        entry.stageEffect = launch(entry, request, io, user = null)
    }

    // Told at the next settle, so its machine hears it as an input of its own, not inside the step that asked.
    private fun skipStage(entry: TransferEntry) {
        stageSkips.addLast(entry)
    }

    private fun answerStageSkips() {
        while (true) {
            val entry = stageSkips.removeFirstOrNull() ?: return
            if (entry.outcome == null) guarded(entry) { step(entry, TransferEvent.StageSkipped) }
        }
    }

    // A staging the machine no longer wants stops before its next step, deleting its file; one that waits for the
    // store is forgotten.
    private fun stopUnwantedStaging(entry: TransferEntry) {
        if (entry.stageEffect == null && entry.pendingStage == null) return
        if (entry.machine.wantsStaging) return
        entry.pendingStage = null
        entry.stageEffect?.let(::cancel)
    }

    // Runs [request] on [dispatcher], tracked until its one result is applied; with [run] false its body never runs, as
    // if a cancel had come first. [user] is the user of its transfer's context its caller took for it, given back once
    // its result is applied (§5.16): an effect that carries the context or its transport, sent or not, holds one; a
    // staging, the blocking-I/O lane's checks and file changes, and the hold's own effects hold none. It has no
    // default, so each launch says which.
    private fun launch(
        entry: TransferEntry?,
        request: EffectRequest,
        dispatcher: CoroutineDispatcher,
        run: Boolean = true,
        user: ServiceContext?
    ): EffectId {
        val id = EffectId(++lastEffect)
        val outcome = AtomicReference<EffectOutcome>(EffectOutcome.Cancelled)
        val started = AtomicBoolean(!run)
        // An attempt's own recorder, which the client's credentials provider writes its failure to (D6).
        val context = if (request is EffectRequest.Attempt) dispatcher + CredentialsRecorder() else dispatcher
        // A cancel that takes the flag first keeps the body from running at all.
        val job = pumpScope.launch(context) {
            if (started.compareAndSet(false, true)) outcome.set(environment.runEffect(request))
        }
        effects[id] = RunningEffect(job, request, entry?.id, started, user)
        // Exactly once, even for a job cancelled before it started, whose task then ends at once, its body never run.
        job.invokeOnCompletion { inbox.trySend(CoordinatorInput.Effect(id, outcome.get())) }
        return id
    }

    // One that hasn't started never will; one that has is cancelled off the pump, since a cancel runs the cancellation
    // handlers of what it waits in, the SDK's and the app's own, on the cancelling thread (T10).
    private fun cancel(id: EffectId) {
        val effect = effects[id] ?: return
        if (effect.started.compareAndSet(false, true)) {
            effect.job.cancel()
        } else {
            io.dispatch(EmptyCoroutineContext, Runnable { effect.job.cancel() })
        }
    }

    private fun effectEnded(id: EffectId, outcome: EffectOutcome) {
        // A download's slot, which it holds until its copy loop has stopped, whatever became of its transfer (§5.13).
        releaseSlot(id)
        val effect = effects.remove(id) ?: return
        try {
            when (val request = effect.request) {
                is EffectRequest.Abort -> abortEnded(request.request, outcome)
                // A query that threw is a failed one, which the hold machine asks again after 30 s. One that read the
                // work, or found the process holds nothing, needs no probe before a persisted transfer starts.
                is EffectRequest.HoldQuery -> {
                    val answer = (outcome as? EffectOutcome.HoldQueried)?.answer
                    if (answer is HoldAnswer.Work || answer == HoldAnswer.OtherProcess) workManagerChecked = true
                    hold.answered(request.token, answer)
                }
                // The scheduler logs a WorkManager it can't have; the next need asks again.
                is EffectRequest.ProbeWorkManager -> probed(outcome, request.quiet)
                // A check or a listing that failed found nothing.
                is EffectRequest.CheckSources ->
                    cleanup.sourcesChecked((outcome as? EffectOutcome.SourcesChecked)?.failures.orEmpty())
                is EffectRequest.ListStaging ->
                    cleanup.stagingListed((outcome as? EffectOutcome.StagingListed)?.names.orEmpty())
                is EffectRequest.DeleteStaged -> cleanup.swept(outcome as? EffectOutcome.Swept)
                else -> transferEffectEnded(id, effect, outcome)
            }
        } finally {
            // Last, even when its machine throws, so the SDK clients it used close only once its result is applied.
            effect.user?.release()
        }
    }

    private fun transferEffectEnded(id: EffectId, effect: RunningEffect, outcome: EffectOutcome) {
        val request = effect.request
        val owner = effect.owner ?: return
        val live = entries[owner]
        if (request is EffectRequest.Stage && live?.stageEffect == id) live.stageEffect = null
        val entry = live?.takeIf { it.outcome == null }
        // Its transfer finished first, or no longer wants the bytes, so no machine takes the file it staged: it goes,
        // in order with the writes.
        if (entry == null || request is EffectRequest.Stage && !entry.machine.wantsStaging) {
            if (outcome is EffectOutcome.Staged) writer.deleteFiles(owner, listOf(outcome.file))
            return
        }
        if (request is EffectRequest.Attempt) {
            attemptEnded(entry, request.tag, outcome)
        } else {
            step(entry, event(request, outcome))
        }
    }

    // An attempt's result reaches its machine only while the attempt is its own: live, stopped, or cut short (T5, T6,
    // T7).
    private fun attemptEnded(entry: TransferEntry, tag: AttemptTag, outcome: EffectOutcome) {
        val attempt = entry.attempts.remove(tag) ?: return
        val ended = when (outcome) {
            is EffectOutcome.Attempted -> outcome.outcome
            // Cancelled without a stop: not the coordinator's doing, so a failure, never an interruption (§5.5).
            EffectOutcome.Cancelled ->
                if (attempt.stopping) AttemptOutcome.Interrupted else AttemptOutcome.Failed(ForeignCancellation(null))
            is EffectOutcome.Failed -> AttemptOutcome.Failed(outcome.error)
            else -> error("An attempt came back with another effect's outcome.")
        }
        // Cut short, it fails as its interruption, whatever its cancel threw, unless a 2xx had returned (T7) or its
        // machine stopped it too.
        val interruption = attempt.interruption
        val result = if (interruption != null && !attempt.stopping && ended is AttemptOutcome.Failed) {
            AttemptOutcome.Failed(interruption)
        } else {
            ended
        }
        // Never a stopped attempt or one cut short, and else one that ran wholly visible on a usable network, neither
        // epoch changed (G2).
        val countable = attempt.live && RunGate.countable(attempt.start, gate)
        if (result is AttemptOutcome.Failed && !attempt.stopping && !countable) noteUncounted(entry, result)
        step(entry, TransferEvent.AttemptEnded(tag, result, countable))
    }

    // Once per transfer, so a network that stays broken in the background is seen (D43, R14); no key, no path.
    private fun noteUncounted(entry: TransferEntry, failure: AttemptOutcome.Failed) {
        if (entry.loggedUncounted) return
        val retryClass = RetryPolicy.classify(failure)
        if (retryClass !in loggedUncountedClasses) return
        entry.loggedUncounted = true
        logger.info {
            "Transfer coordinator $hash16: transfer ${entry.id.value} got no response, or a request timeout, during " +
                "an attempt that didn't run wholly visible on a usable network; it waits and retries without " +
                "spending its budget."
        }
    }

    private fun event(request: EffectRequest, outcome: EffectOutcome): TransferEvent = when (request) {
        is EffectRequest.ResolveKey ->
            (outcome as? EffectOutcome.Resolved)?.let { TransferEvent.Resolved(it.key) }
                ?: TransferEvent.ResolveFailed(failure(outcome))
        is EffectRequest.Inspect ->
            (outcome as? EffectOutcome.Inspected)?.let { TransferEvent.Inspected(it.source) }
                ?: TransferEvent.InspectFailed(failure(outcome))
        is EffectRequest.CheckDestination ->
            if (outcome == EffectOutcome.DestinationChecked) {
                TransferEvent.DestinationChecked
            } else {
                TransferEvent.DestinationFailed(failure(outcome))
            }
        is EffectRequest.FreeSpace ->
            TransferEvent.SpaceChecked((outcome as? EffectOutcome.SpaceChecked)?.availableBytes)
        is EffectRequest.Stage ->
            (outcome as? EffectOutcome.Staged)?.let { TransferEvent.Staged(it.file) }
                ?: TransferEvent.StageFailed(failure(outcome))
        is EffectRequest.Checkpoint ->
            (outcome as? EffectOutcome.Checkpointed)
                ?.let { TransferEvent.Checkpointed(request.tag, it.bytes, it.unopenable) }
                ?: TransferEvent.CheckpointFailed(request.tag, failure(outcome))
        is EffectRequest.Move ->
            (outcome as? EffectOutcome.Moved)?.let { TransferEvent.Moved(it.size) }
                ?: TransferEvent.MoveFailed(failure(outcome))
        // Deleted or not, the file is gone or can't be deleted: either way the record may go.
        is EffectRequest.DeleteFile -> TransferEvent.PartialDeleted(request.file)
        is EffectRequest.Attempt, is EffectRequest.Abort, is EffectRequest.HoldQuery,
        is EffectRequest.ProbeWorkManager, is EffectRequest.CheckSources, is EffectRequest.ListStaging,
        is EffectRequest.DeleteStaged -> error(
            "Attempts, aborts, the hold's and the cleanup's effects are routed apart."
        )
    }

    private fun failure(outcome: EffectOutcome) = when (outcome) {
        is EffectOutcome.Failed -> outcome.error
        EffectOutcome.Cancelled -> CoordinatorErrors.interrupted()
        else -> error("An effect came back with another effect's outcome.")
    }

    // A counter of an attempt that isn't live stays undrained, its flag set, so its late bytes post nothing more (T5).
    private fun progressed(tag: AttemptTag, counter: ProgressCounter) {
        val entry = entries[tag.transfer] ?: return
        if (entry.attempts[tag]?.live != true) return
        val bytes = counter.drain()
        counter.takeResponse()?.let { step(entry, TransferEvent.AttemptStarted(tag, it)) }
        if (entry.attempts[tag]?.live == true) step(entry, TransferEvent.Progress(tag, bytes))
    }

    private fun persist(entry: TransferEntry, record: TransferRecord, reason: WriteReason, confirm: Boolean) {
        // A transfer that isn't persisted writes nothing, so no write of it can be confirmed.
        val kind = entry.kind
        if (kind == null) {
            check(!confirm) { "Transfer ${entry.id.value} asked to confirm a write, but isn't persisted." }
            return
        }
        WritePolicy.checkRecord(entry.id, kind, record, reason, entry.record != null, entry.wroteTerminal)
        // One that never became listable has no record to finish: its handle alone gets the result.
        if (entry.record == null && reason == WriteReason.TERMINAL) return
        val written = record.copy(
            revision = entry.revision + 1,
            sequence = entry.recordSequence,
            createdAtMs = entry.createdAtMs,
            updatedAtMs = clock.wallNow(),
            delivered = false
        )
        val first = entry.record == null
        if (enqueue(entry, StoreWriter.Write.Upsert(written))) {
            entry.revision = written.revision
            entry.record = written
            if (confirm) entry.unacknowledgedWrite?.let { entry.confirmations[it] = reason }
            // The store has a record again: the cleanup's next run is due in 24 h, if none is (§5.18).
            if (first && cleanup.isDone) armCleanup()
        }
    }

    private fun persistPart(entry: TransferEntry, part: PartRecord) {
        val kind = entry.kind ?: return
        val record = entry.record
        WritePolicy.checkPart(entry.id, kind, part, record?.uploadId, entry.wroteTerminal)
        val now = clock.wallNow()
        val revision = entry.revision + 1
        if (record != null && enqueue(entry, StoreWriter.Write.Part(part.copy(updatedAtMs = now), revision))) {
            entry.revision = revision
            entry.record = record.copy(revision = revision, updatedAtMs = now)
        }
    }

    private fun enqueue(entry: TransferEntry, write: StoreWriter.Write): Boolean {
        if (!enqueue(entry.id, write)) return false
        entry.unacknowledgedWrite = lastWrite
        return true
    }

    // A write of transfer [id], with or without an entry, in order with every other.
    private fun enqueue(id: TransferId, write: StoreWriter.Write): Boolean {
        val token = StoreToken(id, lastWrite + 1)
        if (!writer.enqueue(write, token)) return false
        lastWrite = token.write
        pendingWrites += 1
        return true
    }

    private fun acknowledged(token: StoreToken) {
        pendingWrites -= 1
        lastAcknowledged = maxOf(lastAcknowledged, token.write)
        val entry = entries[token.transfer] ?: return
        // Cleared before the machine hears, so a Saved that throws leaves the guard no write to wait for.
        val latest = entry.unacknowledgedWrite == token.write
        if (latest) entry.unacknowledgedWrite = null
        // First the machine hears of a write it asked to confirm, then, if it was the latest, the result goes (T3).
        entry.confirmations.remove(token.write)?.let { step(entry, TransferEvent.Saved(it)) }
        if (latest && entry.unacknowledgedWrite == null && entry.outcome != null) deliver(entry)
    }

    private fun finish(entry: TransferEntry, outcome: TransferOutcome) {
        if (entry.outcome != null) return
        // A listable transfer writes its terminal record first (T3), so no record of a finished transfer resumes.
        check(entry.record?.isTerminal != false) { "Transfer ${entry.id.value} finished before its terminal record." }
        entry.outcome = outcome
        endWork(entry)
    }

    // Cancels the transfer's attempts and the effects that end with it; their results are stale from now on. Its wants,
    // its waits for the gate and its deadline go; its uploads' slots are free at once, its download's once it ends. A
    // download's sink lets go of its bytes at once, off the pump, where a large allocation may hold its lock (D48).
    private fun endWork(entry: TransferEntry) {
        entry.attempts.values.forEach { attempt ->
            if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
            cancel(attempt.effect)
            (attempt.request as? AttemptRequest.Get)?.sink?.let { sink ->
                io.dispatch(EmptyCoroutineContext, Runnable { sink.discard() })
            }
        }
        entry.attempts.clear()
        entry.slotWants.clear()
        slotWanters -= entry
        entry.parked.clear()
        entry.deadline = null
        entry.pendingStage = null
        entry.heldCommands.clear()
        unbound -= entry.id
        if (!entry.persisted) unpersistedRunning -= 1
        countRunnable(entry)
        // Its staging among them, which deletes its file.
        effects.filterValues { it.owner == entry.id && it.request.endsWithTransfer }.keys.forEach { cancel(it) }
    }

    // Once its last write is acknowledged (T3): the handle gets the result, and the files the transfer leaves go. One
    // with no handle, rebuilt from the store, keeps its result for listTransfers, its record undelivered, until its
    // first listing makes it a handle.
    private fun deliver(entry: TransferEntry) {
        val outcome = entry.outcome ?: return
        if (entry.deliveredToHandle || entry.resultKept) return
        // Read, and the handle finished, before the latch: a getter that throws leaves it for the guard to deliver.
        val last = if (entry.broken) entry.reported else entry.machine.progress
        val handle = entry.handle
        if (handle == null) {
            entry.resultKept = true
        } else {
            handle.finish(outcome, last)
            entry.deliveredToHandle = true
        }
        // Its user goes at its delivery, taken, kept for a list or not, as Swift's closeRecord lets go of the transfer's
        // context: a closed client's SDK clients wait for no result() (§5.16). An effect still running that carries the
        // context or its transport holds a user of its own.
        giveBackUser(entry)
        // In order with the writes, so before its record goes (§5.15); a broken machine can't delete its partial.
        val files = listOfNotNull(entry.ownedFile, entry.partialFile.takeIf { entry.broken }).distinct()
        if (files.isNotEmpty()) writer.deleteFiles(entry.id, files)
        if (entry.persisted) closeRecord(entry)
        keepForList(entry, handle?.handle?.snapshot ?: finalSnapshot(outcome, last))
    }

    // D35: after closeRecord, a listable result stays for a list with its [final] snapshot and no context; any other
    // goes, as Swift's closeRecord forgets it, and one a result() on another thread took as it was delivered is gone.
    private fun keepForList(entry: TransferEntry, final: S3TransferProgress) {
        if (entries[entry.id] !== entry) return
        if (!entry.persisted || entry.record == null) {
            removeEntry(entry)
            return
        }
        entry.machine = FinishedMachine(final)
        entry.context = null
        capKept(entry)
    }

    // Swift's keepUndelivered: past UNDELIVERED_LIMIT, a result no result() call can take waits in the store alone;
    // one whose abort is in flight waits for abortEnded, as Swift's closeRecord returns early for a pending one, and
    // one offered to a call stays for that call's settle.
    private fun capKept(entry: TransferEntry) {
        if (entry.abort is AbortState.Pending) return
        if (entry.offeredTo == null && unofferedKept() >= UNDELIVERED_LIMIT && entry.operation?.get() == null) {
            keepInStoreOnly(entry)
            return
        }
        untaken += entry.id
        if (entry.handle == null) {
            logger.debug { "Transfer coordinator $hash16 keeps transfer ${entry.id.value}'s result for a list." }
        }
    }

    // The finished results kept for a list, against the one UNDELIVERED_LIMIT: this process's that no call has taken,
    // and those a load kept or reattach failed, as Swift's one undelivered map holds both.
    private fun keptForList(): Int = untaken.size + undelivered.size

    // Those no unsettled call was offered, as Swift's list input frees its results' places at once.
    private fun unofferedKept(): Int =
        untaken.count { entries[it]?.offeredTo == null } + undelivered.values.count { it.offeredTo == null }

    // Lets a finished entry go with its record left undelivered, for a later process's list.
    private fun keepInStoreOnly(entry: TransferEntry) {
        removeEntry(entry)
        logger.debug {
            "Transfer coordinator $hash16 keeps transfer ${entry.id.value}'s result in its store only: it holds " +
                "$UNDELIVERED_LIMIT that no call has taken."
        }
    }

    // A result() call of the entry's own handle returned the result (D35); a refused duplicate shares its ID and this
    // control, never its result, so any other handle's notice is dropped.
    private fun taken(id: TransferId) {
        val entry = entries[id] ?: return
        if (!entry.deliveredToHandle || entry.handle?.taken != true) return
        // Its place under the limit is free, also while its record waits for its abort.
        untaken -= id
        closeRecord(entry)
    }

    // Swift's closeRecord, at delivery, taking (D35) and the abort's end: a pending abort keeps the upload ID, marked
    // delivered once taken; a cleared or refused one deletes a taken record and drops an untaken one's ID; a failed one
    // keeps the ID for startup cleanup, marked delivered once taken; with none, a taken record goes unless it owes an
    // abort, which keeps it marked delivered. A result kept for listTransfers counts as untaken until a listing's
    // hand-out marks its handle taken, which then settles it here as a result() call does.
    private fun closeRecord(entry: TransferEntry) {
        if (!entry.deliveredToHandle && !entry.resultKept) return
        val taken = entry.handle?.taken == true
        val record = entry.record
        when (entry.abort) {
            is AbortState.Pending -> if (taken) rewrite(entry) { it.copy(delivered = true) }
            AbortState.Cleared -> if (taken) forget(entry) else rewrite(entry) { it.copy(uploadId = null) }
            AbortState.Failed, null -> when {
                !taken -> Unit
                record?.owesAbort == true -> {
                    rewrite(entry) { it.copy(delivered = true) }
                    removeEntry(entry)
                }
                else -> forget(entry)
            }
        }
    }

    // Deletes its record, if it has one, and lets the transfer go through removeEntry.
    private fun forget(entry: TransferEntry) {
        if (entry.record != null) enqueue(entry, StoreWriter.Write.Delete)
        removeEntry(entry)
    }

    // Writes its record again with [change] at the next revision, unless unchanged; this dates nothing (§5.11).
    private fun rewrite(entry: TransferEntry, change: (TransferRecord) -> TransferRecord) {
        val record = entry.record ?: return
        val changed = change(record)
        if (changed == record) return
        val written = changed.copy(revision = entry.revision + 1)
        if (enqueue(entry, StoreWriter.Write.Upsert(written))) {
            entry.revision = written.revision
            entry.record = written
        }
    }

    // The only way an entry leaves; whether its record stays is the caller's to say. Its place under the limit goes
    // with it, and a user it still holds (§5.16): a safety net, since its delivery gave that back.
    private fun removeEntry(entry: TransferEntry) {
        if (entries.remove(entry.id) !== entry) return
        untaken -= entry.id
        giveBackUser(entry)
    }

    // Gives back the user [entry]'s submit or bind took, once: the last user of a closed client closes its SDK clients.
    private fun giveBackUser(entry: TransferEntry) {
        if (!entry.holdsUser) return
        entry.holdsUser = false
        entry.context?.release()
    }

    // A user of its own for an effect that carries [entry]'s context or its transport, from its launch until its result
    // is applied, or for an abort's run, from its request until its last try is answered, so one that outlives its
    // transfer's delivery never meets the SDK clients closed, as Swift's effects hold their ServiceContext (§5.16).
    // Safe to take: the entry holds its own until its delivery, and only its steps, which end before that, launch its
    // effects and request its aborts.
    private fun userFor(entry: TransferEntry): ServiceContext {
        val context = checkNotNull(entry.context) { UNBOUND }
        check(entry.holdsUser) { "Transfer ${entry.id.value} launched an effect after its delivery." }
        context.retain()
        return context
    }

    // Fails the handle of a submit the coordinator never took in, and gives back the user its submit took. A handle
    // that already has its result was an entry's, delivered and removed before a later step threw, and the entry
    // gave the user back then.
    private fun refuse(request: TransferRequest, error: AmplifyS3Exception) {
        if (request.handle.refuse(error)) request.context.release()
    }

    // A transfer that isn't persisted can't be listed, so once its operation is collected nothing can get its result.
    // A persisted one's kept result over UNDELIVERED_LIMIT then waits in the store alone; a call's offers hold no
    // place, and a call that returned has settled before its listed operations' releases come.
    private fun released(id: TransferId) {
        val entry = entries[id] ?: return
        if (entry.persisted) {
            if (id in untaken && unofferedKept() > UNDELIVERED_LIMIT && entry.operation?.get() == null) {
                keepInStoreOnly(entry)
            }
            return
        }
        if (entry.outcome != null) return
        logger.debug { "Transfer coordinator $hash16 cancels transfer ${id.value}: its operation was released." }
        commanded(entry, TransferCommand.CANCEL)
    }

    private fun abort(entry: TransferEntry, request: AbortRequest) {
        // Of its own upload, which its record names: the record waits for it, or for the one in flight of that ID.
        if (entry.record?.uploadId == request.uploadId) entry.abort = AbortState.Pending(request.uploadId)
        // One abort per upload ID at a time, its retries included (T4).
        if (request.uploadId in aborts || request.uploadId in abortsAwaitingContext) return
        // A rebuilt upload ended before its bind: the abort waits for a context (bindRebuilt).
        val context = entry.context
        if (context == null) {
            abortsAwaitingContext[request.uploadId] = request
            return
        }
        // Its user from its request until its last try is answered, parked, backing off or sent, since it can outlive
        // its transfer's delivery: a closed client's abort still goes with that client's credentials (§5.16).
        startAbort(request, context, userFor(entry))
    }

    // Sends [request] with [context]'s transport, holding [user] until its last try is answered.
    private fun startAbort(request: AbortRequest, context: ServiceContext, user: ServiceContext) {
        // A run that can't be made gives back the user it was handed.
        val run = try {
            AbortRun(EffectRequest.Abort(request, environment.transports(context)), user, gate)
        } catch (e: Throwable) {
            user.release()
            throw e
        }
        aborts[request.uploadId] = run
        sendAbort(run)
    }

    // A request like any other: it waits while the gate is closed (G1) or ABORT_LIMIT aborts run (§5.18).
    private fun sendAbort(run: AbortRun) {
        parkedAborts.addLast(run)
        launchAborts()
    }

    // At most ABORT_LIMIT at once, none while the gate is closed: the parked runs first, transfers' own and those sent
    // again, then the cleanup's, each in the order asked.
    private fun launchAborts() {
        if (!gate.isOpen) return
        while (abortsRunning < StartupCleanup.ABORT_LIMIT) {
            launchAbort(parkedAborts.removeFirstOrNull() ?: cleanupAbort() ?: return)
        }
    }

    // The cleanup's next abort, a run like a transfer's own on its own budget, holding the user of its context it took
    // as it was queued: one whose client closed or was collected since is sent with it, as in Swift (§5.16).
    private fun cleanupAbort(): AbortRun? {
        val next = cleanup.nextAbort(aborts.keys + abortsAwaitingContext.keys) ?: return null
        val uploadId = next.request.uploadId
        val run = try {
            AbortRun(EffectRequest.Abort(next.request, environment.transports(next.context)), next.context, gate)
        } catch (e: Throwable) {
            next.context.release()
            cleanup.dropAbort(uploadId)
            throw e
        }
        aborts[uploadId] = run
        return run
    }

    // Sent under the gate it then keeps for its countability (G2), with a user of its own, which effectEnded gives
    // back after each try: the run keeps its own between tries.
    private fun launchAbort(run: AbortRun) {
        run.start = gate
        run.user.retain()
        launch(null, run.effect, io, user = run.user)
        abortsRunning += 1
    }

    // S3's not found (NoSuchUpload, NoSuchBucket, a bare 404) clears it too, as in Swift. Another failure is sent again
    // as the policy decides, on the abort's own budget (§5.6, D41); once the policy fails it, Swift's AbortAnswer
    // reads it (d643a9a9e): S3's AccessDenied, which a later try would meet too, clears it, and any other failure
    // leaves the upload ID for a later launch's cleanup. Either warns once with the upload ID, neither a key nor a
    // path.
    private fun abortEnded(request: AbortRequest, outcome: EffectOutcome) {
        // Its place goes to the next parked abort at this input's settle.
        abortsRunning -= 1
        val run = aborts[request.uploadId]
        val failure = (outcome as? EffectOutcome.AbortFailed)?.error
        val answer = AbortAnswer.of(outcome)
        if (answer != AbortAnswer.CLEARED && run != null && failure != null && retried(run, failure)) return
        // Done: the run gives back its user, before effectEnded gives back its try's.
        aborts.remove(request.uploadId)?.user?.release()
        // One the cleanup's records wait for warns once, in the cleanup's words, which say what became of them.
        val cleanups = cleanup.waitsFor(request.uploadId)
        when (answer) {
            AbortAnswer.CLEARED -> logger.debug { "Transfer coordinator $hash16 aborted a multipart upload." }
            AbortAnswer.REFUSED -> if (!cleanups) {
                logger.warn {
                    "Transfer coordinator $hash16 was refused the abort of multipart upload ${request.uploadId} " +
                        "(AccessDenied): the credentials need s3:AbortMultipartUpload. No record keeps the upload; " +
                        "its parts stay until the bucket's lifecycle rule removes them."
                }
            }
            AbortAnswer.FAILED -> if (!cleanups) {
                logger.warn {
                    "Transfer coordinator $hash16 could not abort multipart upload ${request.uploadId}, whose parts " +
                        "S3 keeps until a later launch aborts it, if its record was saved, for at most " +
                        "${StartupCleanup.STALE_DAYS} days, or the bucket's lifecycle rule removes them."
                }
            }
        }
        val waiting = entries.values.filter { it.abort == AbortState.Pending(request.uploadId) }
        waiting.forEach { entry ->
            entry.abort = if (answer == AbortAnswer.FAILED) AbortState.Failed else AbortState.Cleared
            guarded(entry) {
                closeRecord(entry)
                // A delivered result no call has taken meets the limit it waited for, as Swift's keepUndelivered.
                if (entries[entry.id] === entry && (entry.deliveredToHandle || entry.resultKept)) capKept(entry)
            }
        }
        // Whoever asked for it, the cleanup's records of the upload settle by its answer.
        cleanup.abortEnded(request.uploadId, answer)
    }

    // Whether the policy sends [run] again after [failure]: at once, or once its backoff ends, which the wake serves;
    // the records waiting for it wait on.
    private fun retried(run: AbortRun, failure: Throwable): Boolean {
        val countable = RunGate.countable(run.start, gate)
        val decision = retry.decide(AttemptOutcome.Failed(failure), S3Action.ABORT_MULTIPART, countable, run.budget)
        when (decision) {
            RetryDecision.RetryNow -> sendAbort(run)
            is RetryDecision.RetryAfter -> run.dueAt = clock.now().plusSaturating(decision.delay).also(::note)
            is RetryDecision.Fail -> return false
        }
        return true
    }

    // A need for the store: the first persisted submit, a warm start, a list or a hold run, which start the gate's
    // monitors too. One load at a time; one that couldn't reach the store is asked again at the next need, when the
    // store retries its open if its wait is over.
    private fun needStore() {
        environment.monitors.start()
        if (reattach != Reattach.Idle && reattach !is Reattach.OutOfReach) return
        val epoch = storeEpoch + 1
        if (!writer.load(epoch)) return
        storeEpoch = epoch
        reattach = Reattach.Loading(epoch)
    }

    // Load [epoch]'s records, which reattach applies (§5.17) and startup cleanup then prepares from (§5.18), and then
    // the stagings that waited for the load go on, on a store that holds its file, and else keep their bytes in memory
    // (G9), also once applying the records threw; settle() then answers the listTransfers calls that waited for the
    // load. A store that keeps its records in memory has none of earlier launches, and none to clean up; one out of
    // reach is read again at the next need, sparing the transfers taken in until then, and a run attached here can't
    // reach what its file holds: with nothing else runnable, it retries at once (§5.9), as Swift's call defers its
    // session's events while no session of this launch is open. With no file nothing saved can wait, so the run's
    // debounce ends it.
    private fun loaded(epoch: Int, result: LoadResult) {
        if (reattach != Reattach.Loading(epoch)) return
        try {
            when (result) {
                is LoadResult.Records -> {
                    // Done first, so the steps of the transfers it rebuilds see the load through, and the calls that
                    // waited for it are answered also once applying its records threw, as Swift's defer ends its waits.
                    reattach = Reattach.Done(epoch, result.transfers.map { it.record.id })
                    reattachRecords(result.transfers, result.stagingDirectory)
                }
                is LoadResult.MemoryOnly -> {
                    reattach = Reattach.Refused(result.reason)
                    takenInBeforeLoad.clear()
                }
                is LoadResult.Unreadable -> {
                    reattach = Reattach.OutOfReach(result.error)
                    if (result.saved && hold.hasLiveRun && !holdWanted()) {
                        logger.debug { "Transfer coordinator $hash16 can't reach its store, so its hold run retries." }
                        hold.letGo(HoldOutcome.RETRY)
                    }
                }
            }
        } finally {
            resolvePendingStages()
        }
        if (result is LoadResult.Records) startCleanupIfDue()
    }

    // The cleanup starts once a client's context is available: bound here first, then registered (§5.10). The start
    // holds a user of it, so each abort it queues takes one of its own though the client closes meanwhile.
    private fun startCleanupIfDue() {
        if (!cleanup.isDue) return
        val context = takeUser(ArrayDeque(availableContexts())) ?: return
        try {
            cleanup.startIfDue(context)
        } finally {
            context.release()
        }
    }

    // The cleanup's next run, 24 h from now unless one is due already; never for a test engine without an interval.
    private fun armCleanup() {
        val interval = environment.cleanupInterval ?: return
        if (cleanupAt == null) cleanupAt = clock.now().plusSaturating(interval).also(::note)
    }

    // Every 24 h of process life (§5.18): this process's results no one took for 7 days go, and the store is read
    // again, in order with the writes, for the rest. The deadline is armed only once a run has ended.
    private fun rerunCleanup() {
        if (!cleanup.rerun()) return
        forgetStaleResults()
        writer.read(++cleanupRun)
    }

    // Its results no result() call or list took, kept for a list (D35), last written more than 7 days ago: their
    // records go in one write, and the coordinator forgets them, each freeing its place under UNDELIVERED_LIMIT. One
    // that still owes an abort stays, as its record does, for a later launch's cleanup.
    private fun forgetStaleResults() {
        val now = clock.wallNow()
        val stale = untaken.mapNotNull { entries[it] }.filter { entry ->
            val record = entry.record
            record != null && !record.owesAbort && StartupCleanup.isStale(record, now)
        }
        if (stale.isEmpty()) return
        stale.forEach(::removeEntry)
        enqueue(stale.first().id, StoreWriter.Write.DeleteAll(stale.map { it.id }))
        logger.debug {
            "Transfer coordinator $hash16 forgot ${stale.size} results no list or result() had for more than " +
                "${StartupCleanup.STALE_DAYS} days."
        }
    }

    // Applies a load's records, oldest first (§5.17 step 3). Each record no transfer here has, and none taken in
    // before the load: an unfinished one is rebuilt into its machine, an uploadData's of its copy in
    // [stagingDirectory], or failed if none can go on from it or, rebuilt, it had not run for 7 days (§5.18); a
    // finished one no handle got is kept for listTransfers, up to the limit this process's untaken results count
    // toward too, the rest left in the store, as a delivered one that only owes its abort and a stale one are, for
    // cleanup, and one of a kind this version doesn't know, which no list shows. Cleanup then prepares from what it
    // left, and the rebuilt ones take a client's context, if one is available.
    private fun reattachRecords(stored: List<StoredTransfer>, stagingDirectory: File?) {
        val takenIn = takenInBeforeLoad.toSet()
        takenInBeforeLoad.clear()
        val now = clock.wallNow()
        var rebuilt = 0
        var kept = 0
        var failed = 0
        var skipped = 0
        var left = 0
        // What cleanup prepares from: the uploads rebuilt, and each record failed, as its failed copy.
        val rebuiltIds = HashSet<TransferId>()
        val failedCopies = HashMap<TransferId, TransferRecord>()
        val stale = HashSet<TransferId>()
        stored.forEach { transfer ->
            val record = transfer.record
            val id = record.id
            if (id in takenIn || id in entries || id in awaitingWorkManager || id in undelivered) return@forEach
            if (record.isTerminal) {
                // A stale one takes no place under the limit: cleanup removes it before any list (Swift's c61d1e697).
                if (record.delivered || StartupCleanup.isStale(record, now)) return@forEach
                if (keptForList() >= UNDELIVERED_LIMIT) {
                    left += 1
                    return@forEach
                }
                val finished = UndeliveredTransfer.loaded(record, ++lastSequence)
                if (finished == null) {
                    skipped += 1
                } else {
                    undelivered[id] = finished
                    kept += 1
                }
                return@forEach
            }
            guarded(id, null) {
                val machine = rebuiltMachine(
                    transfer,
                    scope,
                    stagingDirectory,
                    environment.inspector::isSameFile,
                    environment.partialFiles
                )
                if (machine == null) {
                    failed += 1
                    failedCopies[id] = failUnrebuilt(record, stagingDirectory)
                    if (id !in undelivered && record.kind is TransferKind) left += 1
                    return@guarded
                }
                // Failed rather than restarted, as Swift's link fails it, and kept as a later process would load it.
                val staleCopy = cleanup.failIfStale(record)
                if (staleCopy != null) {
                    failedCopies[id] = staleCopy
                    stale += id
                    if (keptForList() < UNDELIVERED_LIMIT) {
                        UndeliveredTransfer.loaded(staleCopy, ++lastSequence)?.let { undelivered[id] = it }
                        kept += 1
                    } else {
                        left += 1
                    }
                    return@guarded
                }
                takeIn(record, machine)
                rebuiltIds += id
                rebuilt += 1
            }
        }
        logger.debug {
            "Transfer coordinator $hash16 loaded ${stored.size} saved transfers: it rebuilt $rebuilt, kept $kept " +
                "finished ones for a list, failed $failed it can't resume and skipped $skipped with no result to " +
                "list; it left $left finished ones in its store, past the $UNDELIVERED_LIMIT it keeps."
        }
        // Cleanup sees each record failed here as its failed copy, whose abort it sends (Swift's 4b3d41364).
        cleanup.prepare(stored.map { failedCopies[it.record.id] ?: it.record }, rebuiltIds, stale, failedCopies.keys)
        bindRebuilt()
        val waiting = unbound.count { id -> entries[id]?.let { wantsContext(it) } == true }
        if (waiting > 0) {
            logger.debug { "Transfer coordinator $hash16: $waiting rebuilt transfers wait for a client of the bucket." }
        }
    }

    // Takes in transfer [record], rebuilt into [machine]: it goes on from the record's revision, creation and order,
    // with no handle until its first listing makes one and no context until one binds it (§5.10). Not a submit, it
    // neither waits for WorkManager's probe nor is refused, and counts for the hold from this first step, which shows
    // it.
    private fun takeIn(record: TransferRecord, machine: TransferMachine) {
        val entry = TransferEntry(
            id = record.id,
            kind = checkNotNull(record.kind as? TransferKind) { "Transfer ${record.id.value}'s kind isn't known." },
            machine = machine,
            handle = null,
            context = null,
            sequence = ++lastSequence,
            createdAtMs = record.createdAtMs,
            reported = machine.progress
        )
        entry.recordSequence = record.sequence
        entry.revision = record.revision
        entry.record = record
        entries[record.id] = entry
        unbound += record.id
        carryOutStep(entry, emptyList(), dueAt = null)
    }

    // An unfinished [record] no machine can go on from fails (§5.17 step 3): a download's partial goes first, as a
    // failed download's does (§5.15), so a death between the two leaves the record to fail again, not an orphan file;
    // then it is saved failed and undelivered at its next revision, dated now, its upload ID kept for cleanup's abort,
    // and only then an uploadData's staged copy goes, as an ended upload's does (§5.15). It is kept for listTransfers
    // unless the limit is reached, or its kind is one this version doesn't know, which no list shows, as Swift's store
    // drops such a row at its read; returns the failed record.
    private fun failUnrebuilt(record: TransferRecord, stagingDirectory: File?): TransferRecord {
        val error = ReattachErrors.cannotResume(record)
        val failed = record.copy(
            revision = record.revision + 1,
            status = TransferStatus.FAILED,
            updatedAtMs = clock.wallNow(),
            delivered = false,
            lastError = StoredError.of(error)
        )
        unrebuiltPartial(record)?.let { writer.deleteFiles(record.id, listOf(it)) }
        enqueue(record.id, StoreWriter.Write.Upsert(failed))
        record.stagedCopy(stagingDirectory)?.let { writer.deleteFiles(record.id, listOf(it)) }
        logger.debug { "Transfer coordinator $hash16 failed saved transfer ${record.id.value}: it can't resume it." }
        if (record.kind is TransferKind && keptForList() < UNDELIVERED_LIMIT) {
            undelivered[record.id] =
                UndeliveredTransfer(failed, Result.Failure(error), failed.finalProgress, ++lastSequence)
        }
        return failed
    }

    // The partial file a download's [record] names beside its local file, if it names both.
    private fun unrebuiltPartial(record: TransferRecord): File? {
        if (record.kind != TransferKind.DOWNLOAD_FILE) return null
        val name = record.partialName ?: return null
        val directory = record.localPath?.takeIf { it.isAbsolute }?.parentFile ?: return null
        return File(directory, name)
    }

    // A listTransfers call, after its bucket (§4.7): its client binds, binding the rebuilt transfers that wait for a
    // context, as a registration does (§5.10), then it waits for WorkManager's answer as a persisted submit does (D53),
    // then for the store's load, a need of the store like any other (§5.17 step 1), which reattach applies first.
    private fun listRequested(input: CoordinatorInput.ListTransfers) {
        val list = WaitingList(input.reply)
        waitingLists[input.token] = list
        bindClient(input.context)
        if (holds != null && !workManagerChecked) {
            list.awaitingWorkManager = true
            probeWorkManager()
        } else {
            needStore()
        }
    }

    // Each list whose waits are over, in call order: a store out of reach fails it with the store's own error (D37); a
    // refused one lists this process's transfers, and a loaded one those its load rebuilt or kept too.
    private fun answerLists() {
        if (waitingLists.isEmpty() || reattach is Reattach.Loading) return
        val ready = waitingLists.filterValues { !it.awaitingWorkManager }
        ready.forEach { (token, list) ->
            waitingLists.remove(token)
            val answer = try {
                when (val state = reattach) {
                    is Reattach.OutOfReach -> Result.Failure(CoordinatorErrors.storeOutOfReach(state.error))
                    else -> {
                        if (state is Reattach.Refused) noteRefusedList(state.reason)
                        Result.Success(listed(token))
                    }
                }
            } catch (e: Throwable) {
                // A bug fails the call alone, never the pump or a transfer, and offers nothing.
                logger.warn { "Transfer coordinator $hash16 could not list its transfers: ${e.javaClass.name}." }
                Result.Failure(CoordinatorErrors.listDefect(e))
            }
            later { list.reply.complete(answer) }
        }
    }

    // Once per coordinator: a list in a process whose store keeps its records in memory has no earlier launch's.
    private fun noteRefusedList(reason: MemoryOnlyReason) {
        if (loggedRefusedList) return
        loggedRefusedList = true
        logger.info {
            "Transfer coordinator $hash16 lists only this process's transfers: its store keeps its records in memory " +
                "(${reason.name.lowercase()})."
        }
    }

    // D37's list for call [token]: each persisted transfer whose key is known, oldest first, with its live operation or
    // a new one onto its handle, which a rebuilt one gets at its first listing; a finished one only while no result()
    // call or listing has taken its result, offered to this call alone until it settles; and each finished one a load
    // kept or reattach failed, with a new operation holding its result, offered so too. Built whole before any offer is
    // made, so a throw offers nothing.
    private fun listed(token: Long): List<S3Transfer> {
        val bucket = S3BucketInfo(scope.bucket, scope.region)
        val found = ArrayList<ListedEntry>()
        val offered = ArrayList<TransferEntry>()
        entries.values.forEach { entry ->
            // Never a downloadData, nor a transfer whose key isn't known yet, which has no record.
            val kind = entry.kind ?: return@forEach
            val record = entry.record ?: return@forEach
            val handle = entry.handle ?: handleFor(entry, kind)
            val finished = entry.deliveredToHandle
            if (finished && (entry.offeredTo != null || handle.taken)) return@forEach
            val listedKind = handle.listedKind(operationOf(entry, handle)) ?: return@forEach
            val transfer = listedTransfer(record, kind, listedKind, bucket)
            found += ListedEntry(transfer, record.createdAtMs, entry.sequence, entry.id)
            if (finished) offered += entry
        }
        val loaded = ArrayList<UndeliveredTransfer>()
        undelivered.values.forEach { kept ->
            if (kept.offeredTo != null) return@forEach
            // Only a kind this version knows is kept: no list could show another.
            val kind = kept.record.kind as? TransferKind ?: return@forEach
            val handle = HandleRef.of(kind, kept.id, kept.final, control, environment.delivery)
            handle.finish(kept.outcome, kept.final)
            val listedKind = handle.listedKind(handle.newOperation()) ?: return@forEach
            val transfer = listedTransfer(kept.record, kind, listedKind, bucket)
            found += ListedEntry(transfer, kept.record.createdAtMs, kept.sequence, kept.id)
            loaded += kept
        }
        if (offered.isNotEmpty() || loaded.isNotEmpty()) {
            offered.forEach { it.offeredTo = token }
            loaded.forEach { it.offeredTo = token }
            offers[token] = offered.map { it.id } + loaded.map { it.id }
        }
        return found.sortedWith(ListedEntry.ORDER).map { it.transfer }
    }

    // A rebuilt transfer's first listing gives it a handle showing what it last reported, which it reports to from then
    // on; one that finished with no handle has it finished at once with the result it kept, as Swift's operation(of:)
    // makes a handle for a transfer that has none.
    private fun handleFor(entry: TransferEntry, kind: TransferKind): HandleRef<*> {
        val handle = HandleRef.of(kind, entry.id, entry.reported, control, environment.delivery)
        entry.handle = handle
        if (entry.resultKept) {
            handle.finish(checkNotNull(entry.outcome), entry.machine.progress)
            entry.resultKept = false
            entry.deliveredToHandle = true
        }
        return handle
    }

    // [entry]'s live operation, its weak reference read once, or a new one onto [handle], tracked in its place, so
    // concurrent lists agree on it while the app holds it.
    private fun operationOf(entry: TransferEntry, handle: HandleRef<*>): S3Operation<*> {
        entry.operation?.get()?.let { return it }
        return handle.newOperation().also { entry.operation = releases.track(entry.id, it) }
    }

    // Call [token]'s last input: one that gave up while it waited waits no more, and each finished transfer it was
    // offered is delivered if it returned them, its handle marked taken and its record then settled by closeRecord as a
    // result() call's is, or else stays for the next call. One a result() call took meanwhile was settled then.
    private fun listSettled(token: Long, taken: Boolean) {
        waitingLists.remove(token)
        val offered = offers.remove(token) ?: return
        var handedOut = 0
        offered.forEach { id ->
            val entry = entries[id]?.takeIf { it.offeredTo == token }
            if (entry != null) {
                entry.offeredTo = null
                if (!taken || entry.handle?.markTaken() != true) return@forEach
                handedOut += 1
                untaken -= id
                guarded(entry) { closeRecord(entry) }
                return@forEach
            }
            val kept = undelivered[id]?.takeIf { it.offeredTo == token } ?: return@forEach
            kept.offeredTo = null
            if (!taken) return@forEach
            handedOut += 1
            undelivered.remove(id)
            guarded(id, null) { settleLoaded(kept) }
        }
        if (handedOut > 0) logger.debug { "Transfer coordinator $hash16 handed out $handedOut finished transfers." }
    }

    // A handed-out result a load kept or reattach failed, which has no entry for closeRecord: its record goes, or, while
    // its abort is owed, is written again delivered at its next revision, dated now, as Swift's settleDelivered settles
    // an undelivered transfer's.
    private fun settleLoaded(kept: UndeliveredTransfer) {
        val record = kept.record
        if (!record.owesAbort) {
            enqueue(kept.id, StoreWriter.Write.Delete)
            return
        }
        val delivered = record.copy(revision = record.revision + 1, updatedAtMs = clock.wallNow(), delivered = true)
        enqueue(kept.id, StoreWriter.Write.Upsert(delivered))
    }

    // Gives Due, at the time the wake woke, to every transfer whose deadline has passed, earliest first, and sends each
    // abort whose backoff is over, then finds the next deadline with the scan a tick makes; a stale tick does nothing.
    private fun ticked(generation: Long, now: Long) {
        if (!wake.accept(generation)) return
        val due = ArrayList<Pair<TransferEntry, Long>>()
        entries.values.forEach { entry ->
            val deadline = entry.activeDeadline
            if (entry.outcome == null && deadline != null && deadline <= now) due += entry to deadline
        }
        due.sortWith(compareBy({ it.second }, { it.first.sequence }))
        due.forEach { (entry, _) ->
            guarded(entry) {
                step(entry, TransferEvent.Due, now)
                if (entry.outcome == null && entry.activeDeadline == null && entry.deadline != null) {
                    logger.debug {
                        "Transfer coordinator $hash16: transfer ${entry.id.value} kept a deadline that has passed; " +
                            "it waits for its next event."
                    }
                }
            }
        }
        // An abort whose backoff is over goes again, or waits for the gate or a free place.
        aborts.values.filter { run -> run.dueAt?.let { it <= now } == true }.forEach { run ->
            run.dueAt = null
            sendAbort(run)
        }
        // Taken now, run last: a defect in the cleanup costs no other deadline the tick notes.
        val rerun = cleanupAt?.let { it <= now } == true
        if (rerun) cleanupAt = null
        // settle() polls after this input, and arms the next poll.
        if (releasePollAt?.let { it <= now } == true) releasePollAt = null
        if (blockCutAt?.let { it <= now } == true) {
            blockCutAt = null
            cutShort()
        }
        // The monitor reads the importance off the pump, and posts a change; settle() arms the next poll if needed.
        if (importancePollAt?.let { it <= now } == true) {
            importancePollAt = null
            environment.monitors.reread()
        }
        hold.ticked(now, holdWanted())
        entries.values.forEach { if (it.outcome == null) note(it.activeDeadline) }
        aborts.values.forEach { note(it.dueAt) }
        note(releasePollAt)
        note(importancePollAt)
        // A cut still to come, which a tick for an earlier deadline took the wake from.
        note(blockCutAt)
        note(cleanupAt)
        if (rerun) rerunCleanup()
    }

    // The gate as an input leaves it (§5.8): a block of the network is timed, and each transfer with an attempt in
    // flight that its machine hasn't stopped, cut short or not, hears how the gate changed under it, so an upload's
    // watchdog follows the gate, and a reopening re-arms one the closure held while a cut attempt's effect runs on
    // (§5.19, spike S6).
    private fun regate(next: RunGate) {
        val previous = gate
        gate = next
        if (!next.network.blocked) {
            blockCutAt = null
        } else if (!previous.network.blocked) {
            blockCutAt = clock.now().plusSaturating(BLOCK_CUT).also(::note)
        }
        val change = GateChange.of(previous, next) ?: return
        entries.values.filter { entry -> entry.attempts.values.any { !it.stopping } }.forEach { entry ->
            guarded(entry) { step(entry, TransferEvent.GateChanged(change)) }
        }
    }

    // Every attempt in flight but a Create, once the network has been blocked for 2 s without a break: none moves a
    // byte behind a block, so each is cancelled as a stop is, its result to follow as an uncounted interruption, which
    // starts its request again once the gate reopens. Its transfer shows WAITING from the cut, even while an effect
    // ignores the cancel, rather than IN_PROGRESS until a timeout or a freeze (§5.8 rule 2, spikes S6, S10). Shorter
    // blocks, such as a job's end, leave them alone. A Create runs on to its answer or its timeout, its transfer
    // already WAITING: only its answer names an upload S3 may have made, which a cancel meanwhile aborts (T8).
    private fun cutShort() {
        val cuttable = { attempt: AttemptState -> attempt.live && attempt.request !is AttemptRequest.Create }
        val touched = entries.values.filter { entry -> entry.attempts.values.any(cuttable) }
        var cut = 0
        touched.forEach { entry ->
            entry.attempts.values.filter(cuttable).forEach { attempt ->
                attempt.interruption = AttemptInterruption.blocked()
                if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
                cancel(attempt.effect)
                cut += 1
            }
        }
        // Shown as the cut leaves them now: a machine hears of it only with its attempt's result.
        touched.forEach { entry ->
            guarded(entry) {
                publish(entry)
                countRunnable(entry)
            }
        }
        if (cut > 0) {
            logger.debug {
                "Transfer coordinator $hash16: the network has been blocked for 2 s, so it stopped every attempt in " +
                    "flight but a Create, $cut in all; each starts again, uncounted, once the gate is open."
            }
        }
    }

    // What waited for the gate, now that it is open: each transfer's control requests, in submission order; aborts
    // follow, as the cap allows. Each such transfer is shown as its machine shows it again.
    private fun launchParked() {
        if (!hasParked) return
        hasParked = false
        entries.values.filter { it.parked.isNotEmpty() }.forEach { entry ->
            val parked = entry.parked.toList()
            entry.parked.clear()
            guarded(entry) {
                parked.forEach { (tag, request) -> launchAttempt(entry, tag, request) }
                publish(entry)
                countRunnable(entry)
            }
        }
    }

    // Each free slot to the transfer that wants one and holds fewest, then the earliest submitted (D45). A grant its
    // machine doesn't start an attempt with lapses, and the transfer, still first in line, is offered the slot for its
    // next want. One that takes it for none of its wants, or asks for a slot again in a grant's step, stops the
    // granting until the next input's settle, unless it finished in that step, as Swift's grantPartSlots returns when
    // an upload takes no slot: a machine that wants a slot again at every grant can't hold the pump.
    private fun grantSlots() {
        while (slotHolds.size < SLOT_LIMIT) {
            val entry = slotWanters.minWithOrNull(compareBy({ it.slotsHeld }, { it.sequence })) ?: return
            val tag = entry.slotWants.removeFirst()
            if (entry.slotWants.isEmpty()) slotWanters -= entry
            val pending = PendingGrant(entry, tag)
            grant = pending
            entry.slotsHeld += 1
            val asked = entry.slotsAsked
            guarded(entry) { step(entry, TransferEvent.SlotGranted(tag)) }
            if (grant === pending) {
                grant = null
                entry.slotsHeld -= 1
                if (entry.outcome == null) {
                    logger.debug {
                        "Transfer coordinator $hash16: transfer ${entry.id.value} took no slot it was granted."
                    }
                    if (entry.slotsAsked != asked || entry.slotWants.isEmpty()) return
                }
            }
        }
    }

    // A running data attempt's slot, once its upload stops or its effect ends; a second release finds nothing.
    private fun releaseSlot(effect: EffectId) {
        val holder = slotHolds.remove(effect) ?: return
        holder.slotsHeld -= 1
    }

    // Every 10 s while a transfer that isn't persisted runs, for a queue whose releases come with no input (D36).
    private fun keepReleasePoll() {
        if (!releases.needsTimedPoll || unpersistedRunning == 0) {
            releasePollAt = null
        } else if (releasePollAt == null) {
            releasePollAt = clock.now().plusSaturating(RELEASE_POLL_INTERVAL).also(::note)
        }
    }

    // Every 30 s while work waits with no grant, so an FGS that starts opens the gate, or while transfers run visible
    // on the importance alone, so one that stops ends visibility: neither has a callback (§5.8). An attached hold run
    // keeps the gate open, not visibility, so it still polls: visibility decides what counts and what wants a hold.
    // A hidden process with a run here that has no network polls too, as its grant may rest on the importance alone,
    // so a job's binding, or the end of the one that backs it, is seen.
    private fun keepImportancePoll() {
        val grant = gate.grant
        val waiting = !grant.isGranted && hasParkedWork()
        val onImportance = persistedRunnable + unpersistedRunnable > 0 && grant.visible && !grant.activityStarted
        val runOnImportance = hold.hasLiveRunWithoutNetwork && !grant.visible
        if (!environment.monitors.pollsImportance || !(waiting || onImportance || runOnImportance)) {
            importancePollAt = null
        } else if (importancePollAt == null) {
            importancePollAt = clock.now().plusSaturating(IMPORTANCE_POLL_INTERVAL).also(::note)
        }
    }

    // A slot want, or a request or an abort parked behind the gate, the cleanup's included.
    private fun hasParkedWork(): Boolean = slotWanters.isNotEmpty() ||
        parkedAborts.isNotEmpty() ||
        cleanup.hasQueuedAborts ||
        (hasParked && entries.values.any { it.parked.isNotEmpty() })

    // §5.9's predicate, policy EAGER: some persisted transfer is runnable, or some other is while the process is known
    // not to be visible; never where another process holds the scope's lock, or in a process that doesn't run
    // WorkManager's workers (G9), whose saved transfers run only while it is visible. A persisted transfer counts once
    // the store's load has said whether another process holds the lock, so it never enqueues where another does; one
    // that isn't persisted loads no store, so it doesn't wait for that answer; one rebuilt from the store that waits
    // for a client's context counts only during a run's bind wait. While a run attached here waits for the load it
    // triggered, the hold stays wanted, so its debounce starts only once the load has answered.
    private fun holdWanted(): Boolean {
        if (holds == null || !workersHere) return false
        if ((reattach as? Reattach.Refused)?.reason == MemoryOnlyReason.LOCK_HELD_ELSEWHERE) return false
        if (reattach is Reattach.Loading && hold.hasLiveRun) return true
        val persisted = persistedRunnable > 0 && reattach !is Reattach.Loading
        val waiting = waitingForContext > 0 && inBindWait()
        val grant = gate.grant
        return persisted || waiting || (unpersistedRunnable > 0 && grant.known && !grant.visible)
    }

    // Whether a run attached here is in its bind wait: less than 10 s since the latest run's attach (§5.10 step 6).
    private fun inBindWait(): Boolean = hold.hasLiveRun && bindWaitEnds?.let { clock.now() < it } == true

    // While a run is attached and a rebuilt transfer waits for a client's context, the bind wait's end is noted for the
    // wake. Once it has passed, with nothing else runnable, the runs are let go at once (§5.9), as §5.10 step 6's run
    // with no context completes: to retry, or idle once each transfer that waits was last saved more than 7 days ago.
    private fun keepBindWait() {
        val ends = bindWaitEnds ?: return
        if (waitingForContext == 0 || !hold.hasLiveRun) return
        if (clock.now() < ends) {
            note(ends)
            return
        }
        bindWaitEnds = null
        if (holdWanted()) return
        val outcome = letGoOutcome()
        noteBindWaitEnded(outcome)
        hold.letGo(outcome)
    }

    // How a run is let go at the bind wait's end or the 5 s debounce's (D44): to retry while a rebuilt transfer waits
    // for a client's context, unless each that waits is stale by startup cleanup's 7 days, Swift's age, so a bucket no
    // client comes back to stops retrying; else idle, as §5.9's table has it, the store out of reach or not.
    private fun letGoOutcome(): HoldOutcome = if (waitsForClient()) HoldOutcome.RETRY else HoldOutcome.IDLE

    // Whether a rebuilt transfer that waits, runnable, for a client's context isn't stale, exactly 7 days included; a
    // scan of the transfers rebuilt with no context, only when a run is let go.
    private fun waitsForClient(): Boolean {
        if (waitingForContext == 0) return false
        val now = clock.wallNow()
        return unbound.any { id ->
            val entry = entries[id] ?: return@any false
            val record = entry.record ?: return@any false
            entry.holdCount == HoldCount.WAITING_FOR_CONTEXT && !StartupCleanup.isStale(record, now)
        }
    }

    // Logged at info the first time, so an app that builds its client too late learns why its transfers wait.
    private fun noteBindWaitEnded(outcome: HoldOutcome) {
        val one = waitingForContext == 1
        val message = if (outcome == HoldOutcome.RETRY) {
            val seconds = BIND_WAIT / NANOS_PER_SECOND
            val waited = if (one) "1 saved transfer waited" else "$waitingForContext saved transfers waited"
            "Transfer coordinator $hash16: $waited $seconds s for a client of the bucket, so its hold run retries; " +
                "build a client with this bucket as its default bucket or in its buckets, in Application.onCreate, " +
                "and keep a reference to it."
        } else {
            val (waiting, was) = if (one) {
                "the saved transfer that waits" to "was"
            } else {
                "the $waitingForContext saved transfers that wait" to "were"
            }
            "Transfer coordinator $hash16: $waiting for a client of the bucket $was last saved more than " +
                "${StartupCleanup.STALE_DAYS} days ago, so its hold run ends."
        }
        if (loggedBindWait) {
            logger.debug { message }
        } else {
            loggedBindWait = true
            logger.info { message }
        }
    }

    // What startup cleanup asks of the coordinator, on the pump.
    private inner class CleanupHost : StartupCleanup.Host {
        override val scope: ScopeKey
            get() = this@TransferCoordinator.scope

        override val logger: Logger
            get() = this@TransferCoordinator.logger

        override val inspector: FileInspector
            get() = environment.inspector

        override val stagingDirectory: () -> File
            get() = this@TransferCoordinator.stagingDirectory

        override fun wallNow(): Long = clock.wallNow()

        override fun isLive(id: TransferId): Boolean = id in entries || id in awaitingWorkManager

        override fun unfinishedRecord(id: TransferId): TransferRecord? =
            entries[id]?.takeIf { it.outcome == null }?.record

        override fun keptRecord(id: TransferId): TransferRecord? = undelivered[id]?.record

        // In its place, still offered to the list it was offered to.
        override fun keepRecord(id: TransferId, record: TransferRecord) {
            val kept = undelivered[id] ?: return
            undelivered[id] = UndeliveredTransfer(record, kept.outcome, kept.final, kept.sequence).also {
                it.offeredTo = kept.offeredTo
            }
        }

        override fun dropKept(id: TransferId) {
            undelivered.remove(id)
        }

        // Its machine decides, as for a cancel.
        override fun failTransfer(id: TransferId, error: AmplifyS3Exception): Boolean {
            val entry = entries[id]?.takeIf { it.outcome == null } ?: return false
            guarded(entry) { step(entry, TransferEvent.Fail(error)) }
            return true
        }

        override fun write(id: TransferId, write: StoreWriter.Write) {
            enqueue(id, write)
        }

        override fun deleteFiles(id: TransferId, files: List<File>) {
            writer.deleteFiles(id, files)
        }

        // Found on the writer's lane: the staging directory is read only off the pump.
        override fun deleteStaged(id: TransferId, name: String) {
            writer.deleteFiles(id) { listOf(File(stagingDirectory(), name)) }
        }

        override fun launch(request: EffectRequest) {
            launch(null, request, blockingIo, user = null)
        }

        override fun abortsQueued() = launchAborts()

        // Again in 24 h while the store has records: those the run read, or this process's own.
        override fun runEnded(readRecords: Boolean) {
            if (readRecords || entries.values.any { it.record != null }) armCleanup()
        }
    }

    // What the hold machine asks of the coordinator, on the pump.
    private inner class HoldHost : HoldControl.Host {
        override fun now(): Long = clock.now()

        // Before WorkManager is found a query that can't have it logs at debug, as an app may initialise it later in
        // Application.onCreate than a warm start's load raises the hold (D53); the one re-query 30 s later warns.
        override fun query(token: Long, afterUnavailable: Boolean) {
            val quiet = !afterUnavailable && !workManagerChecked
            launch(null, EffectRequest.HoldQuery(token, scope, checkNotNull(holds), quiet), io, user = null)
        }

        // From apply, in apply order (G6); the operation's result comes back as an input.
        override fun enqueue(token: Long, policy: ExistingWorkPolicy, expedited: Boolean) {
            checkNotNull(holds).enqueue(scope, policy, expedited) { failure ->
                inbox.trySend(CoordinatorInput.WorkOp(token, failure))
            }
        }

        override fun complete(run: HoldRun, outcome: HoldOutcome) {
            later { run.outcome.complete(outcome) }
        }

        override fun outcome(): HoldOutcome = letGoOutcome()

        override fun runsChanged(delta: Int, withNetwork: Boolean) = environment.monitors.holdRuns(delta, withNetwork)

        override fun otherProcess() {
            if (!workersHere) return
            workersHere = false
            logger.info {
                "Transfer coordinator $hash16: this process doesn't run WorkManager's workers, so its saved " +
                    "transfers run only while the app is visible."
            }
        }

        override fun failed(call: String) {
            if (loggedHoldFailure) return
            loggedHoldFailure = true
            logger.warn { "Transfer coordinator $hash16: a hold work $call failed; it asks again in 30 s." }
        }

        override fun note(deadline: Long) = this@TransferCoordinator.note(deadline)
    }

    // The dirty flag: a deadline earlier than any seen since the wake was armed.
    private fun note(deadline: Long?) {
        if (deadline == null) return
        val candidate = wakeCandidate
        if (candidate == null || deadline < candidate) wakeCandidate = deadline
    }

    // Arms the wake only for a deadline earlier than the one it sleeps for (§5.19).
    private fun armWake() {
        val candidate = wakeCandidate ?: return
        wakeCandidate = null
        wake.armFor(candidate)
    }

    // Steps one transfer outside its own input's guard, from settle() or a tick: a throw fails only that transfer.
    private inline fun guarded(entry: TransferEntry, block: () -> Unit) = guarded(entry.id, null, block)

    // As the other, for transfer [id], whose [input] refuses its handle if it throws before the transfer is taken in.
    private inline fun guarded(id: TransferId, input: CoordinatorInput?, block: () -> Unit) {
        val outer = current
        current = id
        try {
            block()
        } catch (e: Throwable) {
            defect(input, e)
        } finally {
            current = outer
        }
    }

    private fun releaseBarriers() {
        while (true) {
            val barrier = barriers.firstOrNull() ?: return
            if (barrier.writes > lastAcknowledged) return
            barriers.removeFirst()
            later { barrier.done.complete(Unit) }
        }
    }

    // Completes a waiter off the pump, as a handle's finish does, so no awaiting coroutine resumes on it (T10).
    private fun later(block: () -> Unit) {
        environment.delivery.scope.launch { block() }
    }

    // Fails the transfer whose work threw, writing its record failed if it has one, or the list call whose input threw,
    // so its caller doesn't wait for ever; logs only the throwable's class.
    private fun defect(input: CoordinatorInput?, error: Throwable) {
        val id = current
        current = null
        try {
            logger.warn {
                val transfer = id?.let { " in transfer ${it.value}" }.orEmpty()
                "Transfer coordinator $hash16 hit an internal error$transfer: ${error.javaClass.name}."
            }
            if (input is CoordinatorInput.ListTransfers) {
                waitingLists.remove(input.token)
                val failure = Result.Failure(CoordinatorErrors.listDefect(error))
                later { input.reply.complete(failure) }
            }
            if (id != null) fail(id, CoordinatorErrors.defect(error), input)
        } catch (e: Throwable) {
            logger.warn { "Transfer coordinator $hash16 could not end a failed transfer: ${e.javaClass.name}." }
        } finally {
            current = null
        }
    }

    private fun fail(id: TransferId, failure: AmplifyS3Exception, input: CoordinatorInput?) {
        val entry = entries[id]
        if (entry == null) {
            // A submit that failed before its transfer was taken in.
            (input as? CoordinatorInput.Submit)?.request?.let { refuse(it, failure) }
            return
        }
        entry.broken = true
        if (entry.outcome == null) {
            entry.outcome = Result.Failure(failure)
            endWork(entry)
            val record = entry.record
            if (record != null && !record.isTerminal) {
                val failed = record.copy(
                    revision = entry.revision + 1,
                    status = TransferStatus.FAILED,
                    updatedAtMs = clock.wallNow(),
                    lastError = StoredError.of(failure)
                )
                if (enqueue(entry, StoreWriter.Write.Upsert(failed))) {
                    entry.revision = failed.revision
                    entry.record = failed
                }
            }
        }
        if (entry.unacknowledgedWrite == null) deliver(entry)
    }

    private fun snapshotNow() = CoordinatorSnapshot(
        transfers = entries.keys.toList(),
        attempts = entries.values.associate { entry -> entry.id to entry.attempts.keys.toSet() },
        slotWants = entries.values.associate { entry -> entry.id to entry.slotWants.toList() },
        effects = effects.size,
        pendingWrites = pendingWrites,
        boundContexts = bound.mapNotNull { it.get() },
        contexts = availableContexts(),
        reattach = reattach,
        abortsInFlight = aborts.keys.toSet(),
        abortsAwaitingContext = abortsAwaitingContext.keys.toList(),
        slotsInUse = slotHolds.size,
        slotsHeld = entries.values.associate { entry -> entry.id to entry.slotsHeld },
        parked = entries.values.associate { entry -> entry.id to entry.parked.keys.toList() },
        parkedAborts = parkedAborts.size,
        gate = gate,
        wakeDeadline = wake.deadline,
        wakeGeneration = wake.generation,
        ticks = wake.ticks,
        staleTicks = wake.staleTicks,
        releasePollAt = releasePollAt,
        blockCutAt = blockCutAt,
        hold = hold.snapshot(),
        holdRunnable = persistedRunnable + unpersistedRunnable + waitingForContext,
        waitingForContext = waitingForContext,
        bindWaitEnds = bindWaitEnds,
        importancePollAt = importancePollAt,
        awaitingWorkManager = awaitingWorkManager.keys.toList(),
        transferContexts = entries.values.associate { entry -> entry.id to entry.context },
        undelivered = undelivered.values.toList(),
        keptResults = entries.values.filter { it.resultKept }.associate { it.id to checkNotNull(it.outcome) },
        takenInBeforeLoad = takenInBeforeLoad.size,
        waitingLists = waitingLists.keys.toList(),
        listOffers = offers.mapValues { it.value.toList() },
        untakenResults = untaken.toList(),
        abortsRunning = abortsRunning,
        cleanup = cleanup.snapshot(cleanupAt)
    )

    // A listTransfers call waiting for WorkManager's answer, then for the store's load, with its reply.
    private class WaitingList(val reply: CompletableDeferred<Result<List<S3Transfer>, AmplifyS3Exception>>) {
        var awaitingWorkManager = false
    }

    private class RunningEffect(
        val job: Job,
        val request: EffectRequest,
        val owner: TransferId?,
        /** Set by whichever comes first: the body starting, or a cancel, which then keeps it from running. */
        val started: AtomicBoolean,
        /** The context of which it holds a user until its result is applied; null for none (§5.16). */
        val user: ServiceContext?
    )

    // Released once every write numbered up to [writes] is acknowledged.
    private class PendingBarrier(val writes: Long, val done: CompletableDeferred<Unit>)

    // The slot being granted to [entry]'s attempt [tag], in the step that gives it.
    private class PendingGrant(val entry: TransferEntry, val tag: AttemptTag)

    // A persisted submit waiting for WorkManager's answer, with its place and creation time, and the commands its
    // handle sent meanwhile, in order.
    private class AwaitingSubmit(val request: TransferRequest, val sequence: Long, val createdAtMs: Long) {
        val commands = mutableListOf<TransferCommand>()
    }

    // An upload ID's abort: its request; the user of its context it holds from its request until its last try is
    // answered, each try taking one more (§5.16); its own budget (§5.6, D41); the gate it was last sent under (G2); and
    // the end of its backoff while it waits to go again.
    private class AbortRun(val effect: EffectRequest.Abort, val user: ServiceContext, var start: RunGate) {
        val budget = RetryBudget()
        var dueAt: Long? = null
    }

    companion object {
        /**
         * The slots a scope's running data requests hold at once, across its transfers (D45): Swift's unmeasured part
         * cap. A stopped upload's request may still be ending once it has given its slot up (MC 23).
         */
        const val SLOT_LIMIT = 4

        /** How often the release queue is polled while a transfer that isn't persisted runs: 10 s (D36). */
        const val RELEASE_POLL_INTERVAL = 10_000_000_000L

        /**
         * How long the network may stay blocked, without a break, before the attempts in flight are cut short: 2 s,
         * past the 4-14 ms blips of a job's end (spike S6).
         */
        const val BLOCK_CUT = 2_000_000_000L

        /** How often the importance is read while §5.8 says it may change with no callback: 30 s. */
        const val IMPORTANCE_POLL_INTERVAL = 30_000_000_000L

        /**
         * How many finished results it keeps for listTransfers, those a load kept or reattach failed and this
         * process's that no call has taken together, those offered to a call that hasn't settled aside, before one no
         * result() call can take waits in the store alone, so an app that never lists them doesn't fill its memory:
         * Swift's `undeliveredLimit`, 1,000 (D35, D37, §5.17 step 3).
         */
        const val UNDELIVERED_LIMIT = 1_000

        /**
         * How long a run's bind wait lasts from its attach (§5.10 step 6): 10 s, in which a rebuilt transfer waiting
         * for a client's context counts as runnable; gate 0c's S3 kept it.
         */
        const val BIND_WAIT = 10_000_000_000L

        private const val NANOS_PER_SECOND = 1_000_000_000L

        private const val STOPPED = "The coordinator has stopped."

        // A transfer rebuilt from the store asks for no request before a client's context binds it.
        private const val UNBOUND = "A transfer asked for a request before a client's context bound it."

        // The failures with no response the uncounted log is for, a request timeout among them (D43, spike S8).
        private val loggedUncountedClasses =
            setOf(RetryClass.NO_RESPONSE, RetryClass.CREDENTIALS_UNREACHABLE, RetryClass.REQUEST_TIMEOUT)

        // What a finished transfer still carries out: ending or cleaning up what it started.
        private val TransferAction.cleansUp: Boolean
            get() = this is TransferAction.CancelAttempt ||
                this is TransferAction.StopAttempt ||
                this is TransferAction.DeletePartial ||
                this is TransferAction.AbortUpload
    }
}

/** What a coordinator holds, for tests. */
internal data class CoordinatorSnapshot(
    val transfers: List<TransferId>,
    val attempts: Map<TransferId, Set<AttemptTag>>,
    val slotWants: Map<TransferId, List<AttemptTag>>,
    val effects: Int,
    val pendingWrites: Int,
    /** The contexts bound here: those of clients that submitted, or registered while it ran, oldest first. */
    val boundContexts: List<ServiceContext>,
    /** The contexts a rebuilt transfer may take, in §5.10's order: the bound ones, then the other registered ones. */
    val contexts: List<ServiceContext>,
    val reattach: Reattach,
    val abortsInFlight: Set<String>,
    /** The upload IDs whose aborts wait for a client's context, their rebuilt uploads ended unbound, in order. */
    val abortsAwaitingContext: List<String>,
    /** The data-request slots its running attempts hold. */
    val slotsInUse: Int,
    val slotsHeld: Map<TransferId, Int>,
    /** Each transfer's control requests waiting for the gate. */
    val parked: Map<TransferId, List<AttemptTag>>,
    val parkedAborts: Int,
    val gate: RunGate,
    /** The deadline the wake sleeps until; null for none. */
    val wakeDeadline: Long?,
    val wakeGeneration: Long,
    val ticks: Long,
    val staleTicks: Long,
    val releasePollAt: Long?,
    /** When a block of the network cuts the attempts in flight short; null while it isn't blocked. */
    val blockCutAt: Long?,
    val hold: HoldSnapshot,
    /**
     * The runnable transfers: unfinished and not shown paused, those of [waitingForContext] included, which count for
     * the hold only during a run's bind wait.
     */
    val holdRunnable: Int,
    /** The rebuilt transfers that wait, runnable, for a client's context. */
    val waitingForContext: Int,
    /**
     * The end of the latest run's bind wait, 10 s after its attach; null before the first attach, and once a wait has
     * ended with a transfer waiting for a context.
     */
    val bindWaitEnds: Long?,
    /** When the importance is next read for the 30 s poll; null for no poll. */
    val importancePollAt: Long?,
    /** The persisted submits waiting for WorkManager's answer before they start (D53), in order. */
    val awaitingWorkManager: List<TransferId>,
    /** Each transfer's client context; null for one rebuilt from the store that no client's has bound yet. */
    val transferContexts: Map<TransferId, ServiceContext?>,
    /** The finished transfers no handle got that it keeps for listTransfers, oldest first. */
    val undelivered: List<UndeliveredTransfer>,
    /** The results of transfers rebuilt from the store that finished with no handle, kept for listTransfers. */
    val keptResults: Map<TransferId, TransferOutcome>,
    /** The transfers it took in before a load's records were applied, which that load spares. */
    val takenInBeforeLoad: Int,
    /** The listTransfers calls waiting for WorkManager's answer or the store's load, by token, in call order. */
    val waitingLists: List<Long>,
    /** The finished transfers each call's reply offered, by token, until the call settles. */
    val listOffers: Map<Long, List<TransferId>>,
    /** This process's finished transfers whose results no call has taken, kept for a list (D35), oldest first. */
    val untakenResults: List<TransferId>,
    /** The abort effects running, a transfer's own and the cleanup's. */
    val abortsRunning: Int,
    /** Startup cleanup's phase, its aborts queued and waited for, and its next run's deadline. */
    val cleanup: CleanupSnapshot
)
