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

import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.util.EnumMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * A transport of scripted calls (§7): each operation answers its calls in order with the answers a test queued, which
 * report progress, wait at gates and return or throw in the call's coroutine. It records every call, whether its
 * coroutine was cancelled, and how many ran at once; an unscripted call is recorded and throws, so it fails its
 * attempt and the test that asserts [unscripted] is empty.
 */
internal class FakeTransport : TransferTransport {
    enum class Operation { PUT, UPLOAD_PART, GET, CREATE, COMPLETE, ABORT, LIST_PARTS, HEAD }

    /** One call: its request, and its body, sink, counter and page marker where it has them. */
    class Call(
        val operation: Operation,
        val request: Any,
        val body: UploadBody? = null,
        val sink: DownloadSink? = null,
        val counter: ProgressCounter? = null,
        val marker: Int? = null
    ) {
        /** Whether its coroutine was cancelled while it ran. */
        @Volatile
        var cancelled = false
            internal set

        /** Whether it has returned or thrown. */
        @Volatile
        var ended = false
            internal set
    }

    private val lock = ReentrantLock()
    private val answers = EnumMap<Operation, ArrayDeque<Answer>>(Operation::class.java)
    private val recorded = mutableListOf<Call>()
    private val unscriptedCalls = mutableListOf<Call>()
    private var running = 0
    private var mostRunning = 0

    /** Queues [answers] for [operation]'s next calls, in order. */
    fun script(operation: Operation, vararg answers: Answer) = lock.withLock {
        this.answers.getOrPut(operation) { ArrayDeque() }.addAll(answers)
    }

    /** Every call so far, oldest first. */
    val calls: List<Call>
        get() = lock.withLock { recorded.toList() }

    /** The calls nothing was scripted for. */
    val unscripted: List<Call>
        get() = lock.withLock { unscriptedCalls.toList() }

    /** The most calls that ran at once. */
    val mostConcurrent: Int
        get() = lock.withLock { mostRunning }

    override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome =
        call(Call(Operation.PUT, request, body = body, counter = counter)) as PutOutcome

    override suspend fun uploadPart(request: PartRequest, body: UploadBody, counter: ProgressCounter): String =
        call(Call(Operation.UPLOAD_PART, request, body = body, counter = counter)) as String

    override suspend fun getObject(request: GetRequest, sink: DownloadSink, counter: ProgressCounter): GetOutcome =
        call(Call(Operation.GET, request, sink = sink, counter = counter)) as GetOutcome

    override suspend fun createMultipartUpload(request: CreateRequest): String =
        call(Call(Operation.CREATE, request)) as String

    override suspend fun completeMultipartUpload(request: CompleteRequest): CompleteOutcome =
        call(Call(Operation.COMPLETE, request)) as CompleteOutcome

    override suspend fun abortMultipartUpload(request: AbortRequest) {
        call(Call(Operation.ABORT, request))
    }

    override suspend fun listParts(request: ListPartsRequest, marker: Int?): PartsPage =
        call(Call(Operation.LIST_PARTS, request, marker = marker)) as PartsPage

    override suspend fun headObject(request: HeadRequest): HeadOutcome =
        call(Call(Operation.HEAD, request)) as HeadOutcome

    private suspend fun call(call: Call): Any? {
        val answer = lock.withLock {
            recorded += call
            val next = answers[call.operation]?.removeFirstOrNull()
            if (next == null) unscriptedCalls += call
            next
        } ?: throw AssertionError("FakeTransport: nothing was scripted for this ${call.operation} call")
        lock.withLock {
            running += 1
            mostRunning = maxOf(mostRunning, running)
        }
        try {
            return answer(call)
        } catch (e: CancellationException) {
            call.cancelled = true
            throw e
        } finally {
            lock.withLock { running -= 1 }
            call.ended = true
        }
    }
}

/** What a scripted call does, in its own coroutine: returns the call's value, or throws. */
internal typealias Answer = suspend FakeTransport.Call.() -> Any?

/** Answers with [value]. */
internal fun returning(value: Any?): Answer = { value }

/** Throws [error]. */
internal fun throwing(error: Throwable): Answer = { throw error }

/** Waits at [gate], cancellably, then answers as [then] does. */
internal fun waitsFor(gate: CompletableDeferred<Unit>, then: Answer): Answer = {
    gate.await()
    then()
}

/** Counts [bytes] into the call's counter, one add each, then answers as [then] does. */
internal fun moves(vararg bytes: Long, then: Answer): Answer = {
    bytes.forEach { checkNotNull(counter).add(it) }
    then()
}

/** A PutObject's success. */
internal fun putSucceeds(eTag: String = "\"etag\""): Answer = returning(PutOutcome(eTag, null))
