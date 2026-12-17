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

import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferControl
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.Hash16
import com.amplifyframework.storage.s3.client.internal.registry.ScopeCoordinator
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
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
 *   been blocked for 2 s without a break, which cuts every attempt in flight short as an uncounted interruption, its
 *   transfer shown `WAITING` from the cut. Each attempt keeps the gate it started under, so a failure with no response
 *   counts only if it ran wholly visible on a usable network (G1, G2), and its transfer hears how the gate changes
 *   under it, for its watchdog (§5.19).
 * - **Slots (D45).** At most four slots are held across the scope's transfers, one per running data request; a free
 *   slot goes to the transfer that wants one and holds fewest, then to the earliest submitted. A grant its machine
 *   doesn't use is offered to the transfer's next want; one that takes it for none of its wants, or asks again in a
 *   grant's step, stops the granting until the next input unless it finished in that step, as Swift's per-upload grant
 *   does. A stopped or cancelled upload gives its slot up at once, though its request may run on until its effect ends
 *   (MC 23); a download only once its effect has ended (G10).
 * - **The wake (§5.19).** One coroutine sleeps until the earliest deadline, re-armed only when a step moves it
 *   earlier; its tick gives `Due` to every transfer whose deadline has passed, then finds the next with one scan.
 * - Its state is the pump's alone: nothing but the inbox reaches it. Its logs name the scope by `hash16` and transfers
 *   by ID, never a key or a path.
 */
internal class TransferCoordinator(
    val scope: ScopeKey,
    private val environment: EngineEnvironment,
    /** The contexts registered for the scope, read lock-only: a rebuilt transfer's fallback after the bound ones. */
    private val registered: () -> List<ServiceContext>
) : ScopeCoordinator {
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
    private val writer = StoreWriter(
        store = environment.stores(scope, writerLane),
        scope = writerScope,
        hash16 = hash16,
        logger = logger,
        acknowledge = { inbox.trySend(CoordinatorInput.Persisted(it)) },
        loaded = { epoch, result -> inbox.trySend(CoordinatorInput.Loaded(epoch, result)) }
    )

    // Read only by the staging effect, off the pump: the first read reads the app's directory, which creates it.
    private val stagingDirectory: () -> File = { environment.locations(scope).stagingDirectory }

    // The pump's state, which only the pump reads or writes.
    private val entries = LinkedHashMap<TransferId, TransferEntry>()
    private val effects = HashMap<EffectId, RunningEffect>()
    private val bound = mutableListOf<WeakReference<ServiceContext>>()
    private val barriers = ArrayDeque<PendingBarrier>()
    private val abortsInFlight = HashSet<String>()
    private var reattach: Reattach = Reattach.Idle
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
    private var gate: RunGate = environment.gate()

    // The effects of running data attempts, which hold a slot each, with their transfers.
    private val slotHolds = HashMap<EffectId, TransferEntry>()

    // The transfers that want a slot, so a grant reads only them.
    private val slotWanters = LinkedHashSet<TransferEntry>()

    // The slot being granted, until its attempt starts in the grant's step, or it lapses.
    private var grant: PendingGrant? = null

    // Aborts waiting for the gate; whether a transfer's control request or an abort waits for it.
    private val parkedAborts = ArrayDeque<EffectRequest.Abort>()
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
     * inbox before any command of its handle. A coordinator that stopped fails the handle at once and returns false.
     */
    fun submit(request: TransferRequest): Boolean {
        if (inbox.trySend(CoordinatorInput.Submit(request)).isSuccess) return true
        request.handle.refuse(CoordinatorErrors.stopped())
        return false
    }

    /** A client registered for the scope: its context can bind transfers no client submitted. Lock-safe. */
    override fun bind(context: ServiceContext) {
        inbox.trySend(CoordinatorInput.Bind(context))
    }

    /** A client was built for the scope: loads the store, so transfers of an earlier launch resume. Lock-safe. */
    fun warmStart() {
        inbox.trySend(CoordinatorInput.WarmStart)
    }

    /** The process's grant changed, as its monitor posts each change (§5.8). Lock-safe. */
    fun grant(state: GrantState) {
        inbox.trySend(CoordinatorInput.Grant(state))
    }

    /** The process's default network changed, as its monitor posts each change (§5.8). Lock-safe. */
    fun network(state: NetworkState) {
        inbox.trySend(CoordinatorInput.Network(state))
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

    /** Stops for good: no more inputs, effects cancelled, queued writes and pending deletes done, the store closed. */
    suspend fun shutdown() {
        inbox.close()
        pumpScope.coroutineContext.job.cancelAndJoin()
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

    /** Once [halt]ed: returns when the pump, the effects and the writer have ended and the store let go of its file. */
    suspend fun awaitHalt() {
        pumpScope.coroutineContext.job.join()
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
        // A tick's steps each guard their own transfer.
        is CoordinatorInput.Submit, is CoordinatorInput.Bind, CoordinatorInput.WarmStart, is CoordinatorInput.Loaded,
        is CoordinatorInput.Tick, is CoordinatorInput.Grant, is CoordinatorInput.Network, is CoordinatorInput.Barrier,
        is CoordinatorInput.Snapshot -> null
    }

    private fun apply(input: CoordinatorInput) {
        PumpDispatcher.checkCurrent()
        when (input) {
            is CoordinatorInput.Submit -> submitNow(input.request)
            is CoordinatorInput.Bind -> bindNow(input.context)
            CoordinatorInput.WarmStart -> needStore()
            is CoordinatorInput.Loaded -> loaded(input.epoch, input.result)
            is CoordinatorInput.Command -> entries[input.id]?.let { step(it, TransferEvent.Command(input.command)) }
            is CoordinatorInput.ResultTaken -> taken(input.id)
            is CoordinatorInput.Effect -> effectEnded(input.id, input.outcome)
            is CoordinatorInput.Progress -> progressed(input.tag, input.counter)
            is CoordinatorInput.Persisted -> acknowledged(input.token)
            is CoordinatorInput.Released -> released(input.id)
            is CoordinatorInput.Tick -> ticked(input.generation, input.now)
            // settle() starts what the gate held back once it is open.
            is CoordinatorInput.Grant -> regate(gate.with(input.state))
            is CoordinatorInput.Network -> regate(gate.with(input.state))
            is CoordinatorInput.Barrier -> barriers.addLast(PendingBarrier(lastWrite, input.done))
            is CoordinatorInput.Snapshot -> {
                val snapshot = snapshotNow()
                later { input.reply.complete(snapshot) }
            }
        }
    }

    // After every input, in §5.5's order: what the open gate held back and the free slots, the wake, the release poll,
    // then the barriers. The hold work adds its decision after the poll, and listTransfers its hand-outs.
    private fun settle() {
        PumpDispatcher.checkCurrent()
        if (gate.isOpen) {
            launchParked()
            grantSlots()
        }
        keepReleasePoll()
        armWake()
        releases.poll().forEach { inbox.trySend(CoordinatorInput.Released(it)) }
        releaseBarriers()
    }

    private fun submitNow(request: TransferRequest) {
        if (request.id in entries) {
            logger.debug { "Transfer coordinator $hash16 refused transfer ${request.id.value}: its ID is in use." }
            request.handle.refuse(CoordinatorErrors.duplicateTransfer())
            return
        }
        current = request.id
        bindNow(request.context)
        val entry = TransferEntry(
            id = request.id,
            kind = request.kind,
            machine = request.machine,
            handle = request.handle,
            context = request.context,
            sequence = ++lastSequence,
            createdAtMs = clock.wallNow(),
            reported = request.machine.progress
        )
        entry.ownedFile = request.machine.ownedFile
        entry.operation = releases.track(request.id, request.operation)
        entries[request.id] = entry
        // The store loads before the first write of the first persisted transfer, which the writer then follows.
        if (entry.persisted) needStore() else unpersistedRunning += 1
        step(entry, TransferEvent.Start)
    }

    private fun bindNow(context: ServiceContext) {
        var known = false
        // Each weak reference read once; the cleared ones go.
        bound.removeAll { reference ->
            val held = reference.get()
            if (held === context) known = true
            held == null
        }
        if (!known) bound += WeakReference(context)
    }

    // The contexts a rebuilt transfer may take, in §5.10's order: those bound here first, then those registered.
    private fun availableContexts(): List<ServiceContext> {
        val first = bound.mapNotNull { it.get() }
        return first + registered().filter { candidate -> first.none { it === candidate } }
    }

    // Gives [event] to the machine at [now] and carries out what it returns, in order; a finished transfer absorbs it
    // (T2). Its deadline is read after, and arms the wake only if it is earlier than the one the wake is armed for.
    private fun step(entry: TransferEntry, event: TransferEvent, now: Long = clock.now()) {
        if (entry.outcome != null) return
        val actions = entry.machine.transition(event, MachineContext(now, clock.wallNow(), retry))
        // Read while the machine is sound, so the file stays known if the machine breaks later.
        entry.ownedFile = entry.machine.ownedFile
        actions.forEach { carryOut(entry, it) }
        if (entry.outcome == null) {
            publish(entry)
            entry.deadline = entry.machine.deadline
            entry.dueAt = now.takeIf { event == TransferEvent.Due }
            note(entry.activeDeadline)
        } else if (entry.unacknowledgedWrite == null) {
            deliver(entry)
        }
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
        entry.handle.publish(progress)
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
            is TransferAction.ResolveKey -> launch(entry, EffectRequest.ResolveKey(action.path, entry.context), io)
            is TransferAction.Inspect ->
                launch(entry, EffectRequest.Inspect(action.file, environment.inspector), blockingIo)
            is TransferAction.CheckDestination ->
                launch(entry, EffectRequest.CheckDestination(action.destination), blockingIo)
            is TransferAction.CheckFreeSpace -> launch(entry, EffectRequest.FreeSpace(action.directory), blockingIo)
            is TransferAction.Stage -> launch(entry, EffectRequest.Stage(action.data, stagingDirectory), io)
            is TransferAction.WantSlot -> {
                entry.slotWants.addLast(action.tag)
                entry.slotsAsked += 1
                slotWanters += entry
            }
            is TransferAction.StartAttempt -> startAttempt(entry, action.tag, action.request)
            is TransferAction.CancelAttempt -> cancelAttempt(entry, action.tag)
            is TransferAction.StopAttempt -> stopAttempt(entry, action.tag)
            is TransferAction.Checkpoint ->
                launch(entry, EffectRequest.Checkpoint(action.tag, action.sink, action.bytes), blockingIo)
            is TransferAction.Move -> launch(entry, EffectRequest.Move(action.partial, action.destination), blockingIo)
            is TransferAction.DeletePartial -> launch(entry, EffectRequest.DeleteFile(action.file), blockingIo)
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
            else -> {
                entry.parked[tag] = request
                hasParked = true
            }
        }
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
        val transport = environment.transports(entry.context)
        val effect = launch(entry, EffectRequest.Attempt(tag, request, transport, counter), io, run = send)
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
            launchAttempt(entry, tag, request, send = false)
            entry.attempts.getValue(tag).stopping = true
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

    // Runs [request] on [dispatcher], tracked until its one result is applied; with [run] false its body never runs, as
    // if a cancel had come first.
    private fun launch(
        entry: TransferEntry?,
        request: EffectRequest,
        dispatcher: CoroutineDispatcher,
        run: Boolean = true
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
        effects[id] = RunningEffect(job, request, entry?.id, started)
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
        val request = effect.request
        if (request is EffectRequest.Abort) {
            abortEnded(request.request, outcome)
            return
        }
        val owner = effect.owner ?: return
        val entry = entries[owner]?.takeIf { it.outcome == null }
        if (entry == null) {
            // Its transfer finished first, so no machine takes the file it staged: it goes, in order with the writes.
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
            (outcome as? EffectOutcome.Checkpointed)?.let { TransferEvent.Checkpointed(request.tag, it.bytes) }
                ?: TransferEvent.CheckpointFailed(request.tag, failure(outcome))
        is EffectRequest.Move ->
            (outcome as? EffectOutcome.Moved)?.let { TransferEvent.Moved(it.size) }
                ?: TransferEvent.MoveFailed(failure(outcome))
        // Deleted or not, the file is gone or can't be deleted: either way the record may go.
        is EffectRequest.DeleteFile -> TransferEvent.PartialDeleted(request.file)
        is EffectRequest.Attempt, is EffectRequest.Abort -> error("Attempts and aborts are routed apart.")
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
            sequence = entry.sequence,
            createdAtMs = entry.createdAtMs,
            updatedAtMs = clock.wallNow(),
            delivered = false
        )
        if (enqueue(entry, StoreWriter.Write.Upsert(written))) {
            entry.revision = written.revision
            entry.record = written
            if (confirm) entry.unacknowledgedWrite?.let { entry.confirmations[it] = reason }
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
        val token = StoreToken(entry.id, lastWrite + 1)
        if (!writer.enqueue(write, token)) return false
        lastWrite = token.write
        pendingWrites += 1
        entry.unacknowledgedWrite = token.write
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
    // its waits for the gate and its deadline go; its uploads' slots are free at once, its download's once it ends.
    private fun endWork(entry: TransferEntry) {
        entry.attempts.values.forEach { attempt ->
            if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
            cancel(attempt.effect)
        }
        entry.attempts.clear()
        entry.slotWants.clear()
        slotWanters -= entry
        entry.parked.clear()
        entry.deadline = null
        if (!entry.persisted) unpersistedRunning -= 1
        effects.filterValues { it.owner == entry.id && it.request.endsWithTransfer }.keys.forEach { cancel(it) }
    }

    // Once its last write is acknowledged (T3): the handle gets the result, and the files the transfer leaves go.
    private fun deliver(entry: TransferEntry) {
        val outcome = entry.outcome ?: return
        if (entry.deliveredToHandle) return
        // Read, and the handle finished, before the latch: a getter that throws leaves it for the guard to deliver.
        val last = if (entry.broken) entry.reported else entry.machine.progress
        entry.handle.finish(outcome, last)
        entry.deliveredToHandle = true
        // Never listed, so nothing more to keep; a persisted one stays until its result is taken.
        if (!entry.persisted) entries.remove(entry.id)
        // In order with the writes, so before its record goes (§5.15); a broken machine can't delete its partial.
        val files = listOfNotNull(entry.ownedFile, entry.partialFile.takeIf { entry.broken }).distinct()
        if (files.isNotEmpty()) writer.deleteFiles(entry.id, files)
    }

    // A result() call of the entry's own handle returned the result (D35); a refused duplicate shares its ID and this
    // control, never its result, so any other handle's notice is dropped.
    private fun taken(id: TransferId) {
        val entry = entries[id] ?: return
        if (entry.deliveredToHandle && entry.handle.taken) settleDelivered(entry)
    }

    // A delivered result's record goes, or, while an abort is owed, stays marked delivered (D35). The listTransfers PR
    // settles its hand-outs here, from ListSettled: taken drops any notice no result() of the entry's own handle sent.
    private fun settleDelivered(entry: TransferEntry) {
        val record = entry.record
        when {
            record == null -> entries.remove(entry.id)
            record.owesAbort -> if (!record.delivered) {
                // The multipart PRs settle it once its abort clears or fails.
                val delivered = record.copy(revision = entry.revision + 1, delivered = true)
                if (enqueue(entry, StoreWriter.Write.Upsert(delivered))) {
                    entry.revision = delivered.revision
                    entry.record = delivered
                }
            }
            else -> {
                enqueue(entry, StoreWriter.Write.Delete)
                entries.remove(entry.id)
            }
        }
    }

    // A transfer that isn't persisted can't be listed, so once its operation is collected nothing can get its result.
    private fun released(id: TransferId) {
        val entry = entries[id] ?: return
        if (entry.persisted || entry.outcome != null) return
        logger.debug { "Transfer coordinator $hash16 cancels transfer ${id.value}: its operation was released." }
        step(entry, TransferEvent.Command(TransferCommand.CANCEL))
    }

    private fun abort(entry: TransferEntry, request: AbortRequest) {
        // One abort per upload ID at a time (T4); the multipart PRs retry it and settle the record it leaves.
        if (!abortsInFlight.add(request.uploadId)) return
        val abort = EffectRequest.Abort(request, environment.transports(entry.context))
        // A request like any other: it waits while the gate is closed (G1).
        if (gate.isOpen) {
            launch(null, abort, io)
        } else {
            parkedAborts.addLast(abort)
            hasParked = true
        }
    }

    private fun abortEnded(request: AbortRequest, outcome: EffectOutcome) {
        abortsInFlight -= request.uploadId
        val result = if (outcome == EffectOutcome.Aborted) "aborted" else "could not abort"
        logger.debug { "Transfer coordinator $hash16 $result a multipart upload." }
    }

    // A need for the store: the first persisted submit, or a warm start. One load at a time; one that couldn't reach
    // the store is asked again at the next need, when the store retries its open if its wait is over.
    private fun needStore() {
        if (reattach != Reattach.Idle && reattach != Reattach.OutOfReach) return
        val epoch = storeEpoch + 1
        if (!writer.load(epoch)) return
        storeEpoch = epoch
        reattach = Reattach.Loading(epoch)
    }

    // The reattach PR rebuilds the loaded records; until then they stay in the store.
    private fun loaded(epoch: Int, result: LoadResult) {
        if (reattach != Reattach.Loading(epoch)) return
        reattach = when (result) {
            is LoadResult.Records -> {
                logger.debug { "Transfer coordinator $hash16 loaded ${result.transfers.size} saved transfers." }
                Reattach.Done(epoch, result.transfers.map { it.record.id })
            }
            is LoadResult.MemoryOnly -> Reattach.Refused(result.reason)
            is LoadResult.Unreadable -> Reattach.OutOfReach
        }
    }

    // Gives Due, at the time the wake woke, to every transfer whose deadline has passed, earliest first, then finds the
    // next deadline with the one scan a tick makes; a stale tick does nothing.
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
        // settle() polls after this input, and arms the next poll.
        if (releasePollAt?.let { it <= now } == true) releasePollAt = null
        if (blockCutAt?.let { it <= now } == true) {
            blockCutAt = null
            cutShort()
        }
        entries.values.forEach { if (it.outcome == null) note(it.activeDeadline) }
        note(releasePollAt)
        // A cut still to come, which a tick for an earlier deadline took the wake from.
        note(blockCutAt)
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

    // Every attempt in flight, once the network has been blocked for 2 s without a break: none moves a byte behind a
    // block, so each is cancelled as a stop is, its result to follow as an uncounted interruption, which starts its
    // request again once the gate reopens. Its transfer shows WAITING from the cut, even while an effect ignores the
    // cancel, rather than IN_PROGRESS until a timeout or a freeze (§5.8 rule 2, spikes S6, S10). Shorter blocks, such
    // as a job's end, leave them alone.
    private fun cutShort() {
        val touched = entries.values.filter { entry -> entry.attempts.values.any { it.live } }
        var cut = 0
        touched.forEach { entry ->
            entry.attempts.values.filter { it.live }.forEach { attempt ->
                attempt.interruption = AttemptInterruption.blocked()
                if (attempt.freesSlotAtStop) releaseSlot(attempt.effect)
                cancel(attempt.effect)
                cut += 1
            }
        }
        // Shown as the cut leaves them now: a machine hears of it only with its attempt's result.
        touched.forEach { entry -> guarded(entry) { publish(entry) } }
        if (cut > 0) {
            logger.debug {
                "Transfer coordinator $hash16: the network has been blocked for 2 s, so it stopped every attempt in " +
                    "flight, $cut in all; each starts again, uncounted, once the gate is open."
            }
        }
    }

    // What waited for the gate, now that it is open: each transfer's control requests, in submission order, then aborts.
    // Each such transfer is shown as its machine shows it again.
    private fun launchParked() {
        if (!hasParked) return
        hasParked = false
        entries.values.filter { it.parked.isNotEmpty() }.forEach { entry ->
            val parked = entry.parked.toList()
            entry.parked.clear()
            guarded(entry) {
                parked.forEach { (tag, request) -> launchAttempt(entry, tag, request) }
                publish(entry)
            }
        }
        while (true) launch(null, parkedAborts.removeFirstOrNull() ?: break, io)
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
    private inline fun guarded(entry: TransferEntry, block: () -> Unit) {
        val outer = current
        current = entry.id
        try {
            block()
        } catch (e: Throwable) {
            defect(null, e)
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

    // Fails the transfer whose work threw, writing its record failed if it has one; logs only the throwable's class.
    private fun defect(input: CoordinatorInput?, error: Throwable) {
        val id = current
        current = null
        try {
            logger.warn {
                val transfer = id?.let { " in transfer ${it.value}" }.orEmpty()
                "Transfer coordinator $hash16 hit an internal error$transfer: ${error.javaClass.name}."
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
            (input as? CoordinatorInput.Submit)?.request?.handle?.refuse(failure)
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
        abortsInFlight = abortsInFlight.toSet(),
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
        blockCutAt = blockCutAt
    )

    private class RunningEffect(
        val job: Job,
        val request: EffectRequest,
        val owner: TransferId?,
        /** Set by whichever comes first: the body starting, or a cancel, which then keeps it from running. */
        val started: AtomicBoolean
    )

    // Released once every write numbered up to [writes] is acknowledged.
    private class PendingBarrier(val writes: Long, val done: CompletableDeferred<Unit>)

    // The slot being granted to [entry]'s attempt [tag], in the step that gives it.
    private class PendingGrant(val entry: TransferEntry, val tag: AttemptTag)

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

        private const val STOPPED = "The coordinator has stopped."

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

/** How far loading the store has come: once per store epoch; the reattach PR rebuilds what a load finds. */
internal sealed interface Reattach {
    data object Idle : Reattach

    data class Loading(val epoch: Int) : Reattach

    /** Load [epoch] read the records of [loaded]. */
    data class Done(val epoch: Int, val loaded: List<TransferId>) : Reattach

    /** The store keeps its records in memory for its life: no hold, staging or sweep (G9). */
    data class Refused(val reason: MemoryOnlyReason) : Reattach

    /** The store could not be opened or read; the next need asks again. */
    data object OutOfReach : Reattach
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
    val blockCutAt: Long?
)
