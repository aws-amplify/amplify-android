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

import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.machines.PartialFileShortened
import com.amplifyframework.storage.s3.client.internal.machines.PartialFileUnopenable
import com.amplifyframework.storage.s3.client.internal.machines.Placement
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.machines.bodyLength
import com.amplifyframework.storage.s3.client.internal.machines.placement
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFiles
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.StagingFiles
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.stageData
import com.amplifyframework.storage.s3.client.internal.work.HoldAnswer
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import java.io.File
import java.io.IOException
import java.util.TreeMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/**
 * Work that suspends, of a transfer or of the coordinator: [perform] runs it off the pump from these immutable inputs
 * alone, so no effect reads or writes coordinator state, and its one result comes back as an input.
 */
internal sealed interface EffectRequest {
    /** Whether a transfer's finish cancels it: file changes and aborts run to their end instead. */
    val endsWithTransfer: Boolean
        get() = true

    /** Resolves [path] with [context]'s identity ID provider, which is app code (T10). */
    data class ResolveKey(val path: S3Path, val context: ServiceContext) : EffectRequest

    /** Inspects an upload's source with [inspector], opening nothing. */
    data class Inspect(val file: File, val inspector: FileInspector) : EffectRequest

    /** Checks a download's destination before its first request, with [files]. */
    data class CheckDestination(val destination: File, val files: DownloadFiles) : EffectRequest

    /** Reads how many bytes [directory]'s volume can take, with [files]. */
    data class FreeSpace(val directory: File, val files: DownloadFiles) : EffectRequest

    /**
     * Stages uploadData's [source] as [name] in the scope's staging directory, which [directory] reads off the pump,
     * the volume's room read by [files]. A cancel stops it before its next step and deletes the file.
     */
    class Stage(
        val source: StagingSource,
        val name: String,
        val directory: () -> File,
        val files: StagingFiles
    ) : EffectRequest {
        /** The file it writes. */
        fun file(): File = File(directory(), name)

        override fun toString(): String = "Stage($source)"
    }

    /** One attempt [tag] of [request] through [transport], counting into [counter]. */
    data class Attempt(
        val tag: AttemptTag,
        val request: AttemptRequest,
        val transport: TransferTransport,
        val counter: ProgressCounter
    ) : EffectRequest

    /**
     * Makes [sink] durable up to [bytes], and comes back with how many of them it holds, or with a partial file there
     * that the app may no longer open.
     */
    data class Checkpoint(val tag: AttemptTag, val sink: DownloadSink, val bytes: Long) : EffectRequest {
        override val endsWithTransfer: Boolean
            get() = false
    }

    /** Renames [partial] onto [destination], with [files]. */
    data class Move(val partial: File, val destination: File, val files: DownloadFiles) : EffectRequest {
        override val endsWithTransfer: Boolean
            get() = false
    }

    /** Deletes [file], a partial or staged file the transfer owns. */
    data class DeleteFile(val file: File) : EffectRequest {
        override val endsWithTransfer: Boolean
            get() = false
    }

    /** Aborts a multipart upload through [transport]; it outlives the transfer that asked for it (T4). */
    data class Abort(val request: AbortRequest, val transport: TransferTransport) : EffectRequest {
        override val endsWithTransfer: Boolean
            get() = false
    }

    /**
     * Query [token] of [scope]'s hold work through [holds], single-flight (§5.9); [quiet] before the coordinator has
     * found WorkManager, except the one re-query after it couldn't be had.
     */
    data class HoldQuery(
        val token: Long,
        val scope: ScopeKey,
        val holds: HoldScheduler,
        val quiet: Boolean = false
    ) : EffectRequest

    /** WorkManager's `getInstance` through [holds], which keeps its first success (§5.9); [quiet] at a warm start. */
    data class ProbeWorkManager(val holds: HoldScheduler, val quiet: Boolean = false) : EffectRequest

    /** Startup cleanup's check of rebuilt uploads' files with [inspector], opening none (§5.18). */
    data class CheckSources(val sources: List<CheckedSource>, val inspector: FileInspector) : EffectRequest

    /** Lists the scope's staging directory, which [directory] reads off the pump, for startup cleanup's sweep. */
    class ListStaging(val directory: () -> File) : EffectRequest {
        override fun toString(): String = "ListStaging"
    }

    /** Deletes the staging directory's entries [names], which no transfer needs, each level read with [inspector]. */
    class DeleteStaged(val directory: () -> File, val names: List<String>, val inspector: FileInspector) :
        EffectRequest {
        override fun toString(): String = "DeleteStaged(${names.size} entries)"
    }
}

/** What an effect came back with: [Cancelled] when its job was cancelled before it had a result, started or not. */
internal sealed interface EffectOutcome {
    data object Cancelled : EffectOutcome

    /** It failed; [error] is the app's own error, or a redacted surrogate of a throwable that wasn't one. */
    data class Failed(val error: AmplifyS3Exception) : EffectOutcome

    data class Resolved(val key: String) : EffectOutcome

    data class Inspected(val source: SourceIdentity) : EffectOutcome

    data object DestinationChecked : EffectOutcome

    data class SpaceChecked(val availableBytes: Long?) : EffectOutcome

    data class Staged(val file: File) : EffectOutcome

    data class Attempted(val outcome: AttemptOutcome) : EffectOutcome

    /**
     * The sink holds [bytes] of those asked durable, or none, as [unopenable], for a partial file there that the app
     * may no longer open.
     */
    data class Checkpointed(val bytes: Long, val unopenable: Boolean = false) : EffectOutcome

    data class Moved(val size: Long) : EffectOutcome

    data object Deleted : EffectOutcome

    data object Aborted : EffectOutcome

    /** The abort failed; [error] is the transport's, as thrown. */
    data class AbortFailed(val error: Throwable) : EffectOutcome

    data class HoldQueried(val answer: HoldAnswer) : EffectOutcome

    /** [failure] is null when WorkManager can be had, or isn't needed in this process, where its workers don't run. */
    data class WorkManagerProbed(val failure: Throwable?) : EffectOutcome

    /** The uploads whose file failed startup cleanup's check, in the order checked. */
    data class SourcesChecked(val failures: List<SourceFailure>) : EffectOutcome

    /** The staging directory's entries' names: none for one that isn't there. */
    data class StagingListed(val names: List<String>) : EffectOutcome

    /** The sweep deleted [deleted] entries, and [left] it couldn't: one it may not delete, or a folder holding one. */
    data class Swept(val deleted: Int, val left: Int) : EffectOutcome
}

/**
 * Runs [request] and returns its outcome. Every throwable becomes a failure, so a defect spends a budget instead of
 * ending the coordinator; a `CancellationException` propagates only while the effect's own job is cancelled.
 */
internal suspend fun perform(request: EffectRequest): EffectOutcome = try {
    when (request) {
        is EffectRequest.ResolveKey -> EffectOutcome.Resolved(request.context.pathResolver().key(request.path))
        is EffectRequest.Attempt -> EffectOutcome.Attempted(attempt(request))
        is EffectRequest.Checkpoint -> checkpoint(request)
        is EffectRequest.DeleteFile -> {
            request.file.delete()
            EffectOutcome.Deleted
        }
        is EffectRequest.Abort -> abort(request)
        is EffectRequest.HoldQuery -> EffectOutcome.HoldQueried(request.holds.query(request.scope, request.quiet))
        is EffectRequest.ProbeWorkManager -> EffectOutcome.WorkManagerProbed(request.holds.probe(request.quiet))
        // Its refusals are local-file errors, which name no path; so are the four below.
        is EffectRequest.Inspect -> EffectOutcome.Inspected(request.inspector.inspect(request.file))
        is EffectRequest.CheckDestination -> {
            request.files.checkDestination(request.destination)
            EffectOutcome.DestinationChecked
        }
        is EffectRequest.FreeSpace -> EffectOutcome.SpaceChecked(request.files.availableBytes(request.directory))
        is EffectRequest.Move -> EffectOutcome.Moved(request.files.move(request.partial, request.destination))
        is EffectRequest.Stage -> EffectOutcome.Staged(stageData(request.source, request.file(), request.files))
        is EffectRequest.CheckSources -> checkSources(request)
        is EffectRequest.ListStaging -> listStaging(request)
        is EffectRequest.DeleteStaged -> deleteStaged(request)
    }
} catch (e: Throwable) {
    rethrowIfOwnCancellation(e)
    EffectOutcome.Failed(e as? AmplifyS3Exception ?: CoordinatorErrors.unexpected(e))
}

// The transport's failure as it threw it, for the retry policy, and the sink's own as a local file's; only the effect's
// own cancellation propagates, and another CancellationException is marked as foreign, so the policy counts it rather
// than taking it for a stop (§5.5). The recorder the coordinator puts in each effect's own context, not a withContext,
// whose cancelled scope would drop a 2xx that had returned (T7), tells the policy what the credentials provider threw;
// but downloadData's OutOfMemoryError, the provider's too, is its sink's validation error alone (gate S15).
private suspend fun attempt(effect: EffectRequest.Attempt): AttemptOutcome = try {
    send(effect)
} catch (e: Throwable) {
    rethrowIfOwnCancellation(e)
    val outOfMemory = outOfMemory(effect.request, e)
    if (outOfMemory != null) {
        AttemptOutcome.Failed(outOfMemory)
    } else {
        val providerFailure = currentCoroutineContext()[CredentialsRecorder]?.lastFailure
        AttemptOutcome.Failed(if (e is CancellationException) ForeignCancellation(e) else e, providerFailure)
    }
}

private suspend fun send(effect: EffectRequest.Attempt): AttemptOutcome {
    val transport = effect.transport
    return when (val request = effect.request) {
        is AttemptRequest.Put -> AttemptOutcome.Put(transport.putObject(request.request, request.body, effect.counter))
        is AttemptRequest.UploadPart ->
            AttemptOutcome.UploadPart(transport.uploadPart(request.request, request.body, effect.counter))
        is AttemptRequest.Get -> try {
            // A partial cut or deleted since holds fewer than the bytes kept: nothing is sent, and the machine goes on
            // from what it holds, so no hole is ever written before the body (§5.15).
            val held = sinkIo { request.sink.holding(request.from) }
            if (held < request.from) throw PartialFileShortened(held)
            // Opened, and made if it isn't there, before anything is sent: a name the folder refuses, or a partial the
            // app may no longer open, fails before the request (spike S13).
            sinkIo { request.sink.open() }
            // An attempt keeps only the bytes counted before it, so a stray chunk of an earlier one goes (§5.13, G10),
            // and writes its own from there, where its response puts them.
            sinkIo { request.sink.truncate(request.from) }
            AttemptOutcome.Get(transport.getObject(request.request, AttemptSink(request), effect.counter))
        } finally {
            // Its file's channel, which the next attempt opens again; a paused download holds no descriptor.
            request.sink.release()
        }
        is AttemptRequest.Create -> AttemptOutcome.Created(transport.createMultipartUpload(request.request))
        is AttemptRequest.Complete -> AttemptOutcome.Completed(transport.completeMultipartUpload(request.request))
        is AttemptRequest.ListParts -> AttemptOutcome.PartsListed(everyPart(transport, request.request))
        is AttemptRequest.Head -> AttemptOutcome.Headed(transport.headObject(request.request))
    }
}

/**
 * One download attempt's view of its transfer's sink: the transport writes the body from position 0, and this puts it
 * where [placement] says its response does, as the machine reads the same response (§5.14). The body goes on from the
 * bytes the attempt kept, or, as a whole object's 200 to a resumed request, from the object's byte 0, rewriting the kept
 * bytes with the same pinned ones; a body placed nowhere, another version's, one of another range than a ranged or
 * resumed attempt asked for, or one that would run past a resumed range, writes nothing, so the kept bytes stay the
 * pinned version's whatever comes (G10). A placed body makes room for the transfer's bytes first.
 */
internal class AttemptSink(private val request: AttemptRequest.Get) : DownloadSink {
    private val sink = request.sink

    // Written by respond before the body's first write, on the thread that then writes; null writes nothing.
    @Volatile
    private var base: Long? = request.from

    override fun respond(response: ObjectResponse) {
        val asked = request.request
        val start = (
            placement(
                response,
                asked.range,
                asked.ifMatch,
                request.from,
                request.wholeObject,
                request.limit
            ) as? Placement.At
            )
            ?.base
        base = start
        if (start != null) response.bodyLength?.let { sink.reserve(start + it) }
    }

    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        val start = base ?: return
        sink.write(start + position, buffer, offset, length)
    }

    override fun truncate(size: Long) {
        val start = base ?: return
        sink.truncate(start + size)
    }

    override fun force() = sink.force()
}

// downloadData's OutOfMemoryError anywhere in its attempt while its sink has an array, thrown or in the first
// RedactedCause.MAX_DEPTH throwables of the cause chain, the credentials provider's included, as its sink's validation
// error, which no retry repeats (gate S15). With no array, the download's memory isn't the cause, as when a thread
// can't start, and another sink's failure is as it was thrown. The sink keeps its bytes: a stopped attempt's failure
// leaves them for the resume, and a failed download's array goes with its result.
private fun outOfMemory(request: AttemptRequest, error: Throwable): AmplifyS3Exception? {
    val sink = (request as? AttemptRequest.Get)?.sink as? DataSink ?: return null
    if (!sink.hasArray) return null
    val outOfMemory = generateSequence(error) { it.cause }.take(RedactedCause.MAX_DEPTH)
        .filterIsInstance<OutOfMemoryError>()
        .firstOrNull() ?: return null
    return DataSink.outOfMemoryDuring(sink.held, outOfMemory)
}

// The bytes the sink holds once durable, fewer than asked for a partial something cut or deleted; or, as unopenable, a
// partial there that the app may no longer open, the fsync the first to open it, as for a rebuilt download that holds
// every byte (spike S13, 2b). That is told apart from 0 bytes, which are every byte of an empty object.
private fun checkpoint(request: EffectRequest.Checkpoint): EffectOutcome.Checkpointed = try {
    val held = sinkIo {
        request.sink.force()
        request.sink.holding(request.bytes)
    }
    EffectOutcome.Checkpointed(held)
} catch (e: PartialFileUnopenable) {
    EffectOutcome.Checkpointed(0, unopenable = true)
}

// A sink's own I/O, which no transport runs: its IOException is the local file's, never the network's (§5.7 step 7).
private inline fun <T> sinkIo(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw CoordinatorErrors.sinkFailed(e)
}

private suspend fun abort(effect: EffectRequest.Abort): EffectOutcome = try {
    effect.transport.abortMultipartUpload(effect.request)
    EffectOutcome.Aborted
} catch (e: Throwable) {
    rethrowIfOwnCancellation(e)
    EffectOutcome.AbortFailed(e)
}

/** The most ListParts pages one listing asks for: one per part at worst. */
internal const val MAXIMUM_PART_PAGES = 10_000

// Every page, until one is the last, gives a marker that doesn't pass the one it was asked after, which a repeated or
// backwards marker of an endpoint other than S3 would (spike J4), or MAXIMUM_PART_PAGES have come. Each part number
// once, its first listing, in number order.
private suspend fun everyPart(transport: TransferTransport, request: ListPartsRequest): List<ListedPart> {
    val parts = TreeMap<Int, ListedPart>()
    var marker: Int? = null
    repeat(MAXIMUM_PART_PAGES) {
        currentCoroutineContext().ensureActive()
        val page = transport.listParts(request, marker)
        page.parts.forEach { parts.putIfAbsent(it.number, it) }
        val next = page.nextMarker ?: return parts.values.toList()
        if (marker?.let { next <= it } == true) return parts.values.toList()
        marker = next
    }
    return parts.values.toList()
}

private suspend fun rethrowIfOwnCancellation(error: Throwable) {
    if (error is CancellationException && !currentCoroutineContext().isActive) throw error
}
