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
package com.amplifyframework.storage.s3.client.internal.transport

import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.model.UploadPartRequest
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ProtocolResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.toBuilder
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext

/**
 * One transfer call's link to its attempt, in the call's coroutine context, where the transfer clients' interceptor
 * finds it (PRB-A:E1): the counter an upload's body counts into, the HTTP status the response came with, which the
 * SDK's outputs don't carry, and the call's result once it came.
 */
internal class ProgressSink(val counter: ProgressCounter) : AbstractCoroutineContextElement(ProgressSink) {
    /** The status of the response the call got, once it came. */
    @Volatile
    var status: Int? = null

    /** The call's own result, of the type its call returns, once the SDK has it, for [withSink] (T7). */
    @Volatile
    var result: Returned<*>? = null

    companion object Key : CoroutineContext.Key<ProgressSink>
}

/**
 * The transfer clients' interceptor (D41, D46): it wraps a PutObject's or an UploadPart's body as OkHttp gets it, in
 * `modifyBeforeTransmit`, after every read the SDK makes first (the ≤ 1 MiB CRC32, and over http:// the payload's
 * SHA-256), and counts what OkHttp takes into the call's [ProgressSink], one pass per write. It also records each
 * response's status, and an upload's result in its last hook. A call without a sink is left as it is.
 */
internal object TransferProgressInterceptor : HttpInterceptor {
    override suspend fun modifyBeforeTransmit(
        context: ProtocolRequestInterceptorContext<Any, HttpRequest>
    ): HttpRequest {
        val sink = currentCoroutineContext()[ProgressSink] ?: return context.protocolRequest
        if (!context.request.isUpload) return context.protocolRequest
        val counted = countedBody(context.protocolRequest.body, sink.counter) ?: return context.protocolRequest
        return context.protocolRequest.toBuilder().apply { body = counted }.build()
    }

    override suspend fun modifyBeforeDeserialization(
        context: ProtocolResponseInterceptorContext<Any, HttpRequest, HttpResponse>
    ): HttpResponse {
        currentCoroutineContext()[ProgressSink]?.status = context.protocolResponse.status.value
        return context.protocolResponse
    }

    // The SDK's own scope ends a call stopped after this hook with the cancellation, so withSink returns this (T7).
    override suspend fun modifyBeforeCompletion(
        context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>
    ): Result<Any> {
        val sink = currentCoroutineContext()[ProgressSink]
        if (sink != null && context.request.isUpload) context.response.getOrNull()?.let { sink.result = Returned(it) }
        return context.response
    }

    private val Any.isUpload: Boolean
        get() = this is PutObjectRequest || this is UploadPartRequest
}

/**
 * [body] as a body that counts each byte OkHttp reads into [counter], or null for one with nothing to count. It keeps
 * the delegate's length and its one-shot and duplex flags, so OkHttp's resend and the engine's framing don't change,
 * and passes the delegate's failures through as they are, a `FileNotFoundException` included (§5.7 step 5). A byte
 * array (`ByteStream.fromBytes`) becomes a replayable source over the same array, keeping its length. The transport's
 * bodies are file and array regions, which reach here as a source or the SDK's aws-chunked wrapper of one, and whole
 * arrays; a channel body is none of them, and a test pins each one counted.
 */
internal fun countedBody(body: HttpBody, counter: ProgressCounter): HttpBody? = when (body) {
    is HttpBody.SourceContent ->
        CountedSourceBody(body.contentLength, body.isOneShot, body.isDuplex, body::readFrom, counter)
    is HttpBody.Bytes -> body.bytes().let { bytes ->
        CountedSourceBody(bytes.size.toLong(), isOneShot = false, isDuplex = false, open = bytes::source, counter)
    }
    is HttpBody.ChannelContent, HttpBody.Empty -> null
}

// A body read as passes: OkHttp opens a replayable body again for each write, and each opening starts a pass; a
// one-shot body hands out its one source, so another opening would continue the same pass. Never V2's wrapper, which
// captures one source and leaves isOneShot true, so OkHttp never resends (spike J2).
private class CountedSourceBody(
    override val contentLength: Long?,
    override val isOneShot: Boolean,
    override val isDuplex: Boolean,
    private val open: () -> SdkSource,
    private val counter: ProgressCounter
) : HttpBody.SourceContent() {
    private val opened = AtomicBoolean()

    override fun readFrom(): SdkSource {
        if (!isOneShot || opened.compareAndSet(false, true)) counter.startPass()
        val source = open()
        return object : SdkSource {
            override fun read(sink: SdkBuffer, limit: Long): Long = source.read(sink, limit).also(counter::add)

            override fun close() = source.close()
        }
    }
}
