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

import androidx.test.core.app.ApplicationProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.smithy.kotlin.runtime.net.url.Url
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Protocol

/** One mebibyte. */
internal const val MIB = 1024L * 1024L

/** The loopback address, the only one a test server listens on. */
internal val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/**
 * MockWebServer 5 on 127.0.0.1 and an ephemeral port, never another interface, speaking HTTP/1.1, as S3 does: over
 * HTTPS it would negotiate h2, which changes how a cut body fails (gate 4.20).
 */
internal fun loopbackServer(): MockWebServer = MockWebServer().apply {
    protocols = listOf(Protocol.HTTP_1_1)
    start(LOOPBACK, 0)
    check(socketAddress.address.isLoopbackAddress) { "A test server must listen on the loopback interface only." }
}

/**
 * A client whose SDK clients send to 127.0.0.1:[port] over http://, path-style, through the SDK's own OkHttp engine,
 * which [configure] may set up, such as its socket read timeout; static test credentials, and nothing goes to AWS.
 * Closing it closes every SDK client it made, so the shared engine closes too, and then its MockWebServer, if any.
 */
@OptIn(ExperimentalAmplifyApi::class)
internal class WireClient private constructor(
    private val mockServer: MockWebServer?,
    port: Int,
    configure: S3Client.Config.Builder.() -> Unit
) : AutoCloseable {
    /** A client of [server]. */
    constructor(server: MockWebServer = loopbackServer(), configure: S3Client.Config.Builder.() -> Unit = {}) :
        this(server, server.port, configure)

    /** A client of another test server on 127.0.0.1:[port]. */
    constructor(port: Int, configure: S3Client.Config.Builder.() -> Unit = {}) : this(null, port, configure)

    val client = AmplifyS3Client(
        ApplicationProvider.getApplicationContext(),
        testCredentials,
        testConfiguration,
        AmplifyS3ClientOptions {
            configureClient {
                endpointUrl = Url.parse("http://127.0.0.1:$port")
                forcePathStyle = true
                configure()
            }
        },
        ClientDependencies(runtime = isolatedRuntime(), logger = RecordingLogger())
    )

    /** The MockWebServer it sends to. */
    val server: MockWebServer
        get() = checkNotNull(mockServer) { "This client sends to another server." }

    /** The client's transport, over its transfer clients. */
    val transport: TransferTransport
        get() = client.core.context.transport

    /** The test bucket's scope, which the client's requests go to. */
    val scope: ScopeKey = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)

    /** [key] in the test bucket, unaccelerated. */
    fun target(key: String = "photos/a.jpg") = ObjectTarget(scope, key, accelerate = false)

    /** The next request the server read, within 5 s. */
    fun request(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "No request came." }

    override fun close() {
        val clients = client.core.context.clients
        // The transfer clients first: a test that sent nothing makes them here, which needs the root open.
        clients.dataClient(testConfiguration.region, accelerate = false).close()
        clients.controlClient(testConfiguration.region).close()
        clients.client(testConfiguration.region, accelerate = false).close()
        client.s3Client.close()
        mockServer?.close()
    }
}

/**
 * A counter for one attempt that records every count it posts, in order, then gives it to [onPost] on the thread that
 * counted it: OkHttp's writer for an upload's body.
 */
internal class RecordingCounter(limit: Long?, private val onPost: (Long) -> Unit = {}) {
    val posted = CopyOnWriteArrayList<Long>()

    val counter: ProgressCounter = ProgressCounter(AttemptTag(TransferId.random(), 0, 1), limit) { counter ->
        val count = counter.drain()
        posted += count
        onPost(count)
    }

    /** The count so far. */
    val bytes: Long
        get() = counter.drain()
}

/** A download sink that keeps its bytes at their positions in memory, and can fail its writes. */
internal class MemorySink : DownloadSink {
    private var data = ByteArray(0)

    /** What [write] throws instead of writing, once set. */
    @Volatile
    var failure: java.io.IOException? = null

    /** The bytes written, up to the highest position written. */
    val content: ByteArray
        @Synchronized get() = data.copyOf()

    @Synchronized
    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        failure?.let { throw it }
        val end = (position + length).toInt()
        if (end > data.size) data = data.copyOf(end)
        buffer.copyInto(data, position.toInt(), offset, offset + length)
    }

    @Synchronized
    override fun truncate(size: Long) {
        data = data.copyOf(size.toInt())
    }

    override fun force() = Unit
}

/** A temporary file of [size] seeded random bytes, deleted at exit. */
internal fun randomFile(size: Long, seed: Int = 7): File {
    val file = Files.createTempFile("transport", ".bin").toFile()
    file.deleteOnExit()
    file.outputStream().use { out ->
        val random = Random(seed)
        val chunk = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            random.nextBytes(chunk)
            val n = minOf(left, chunk.size.toLong()).toInt()
            out.write(chunk, 0, n)
            left -= n
        }
    }
    return file
}

/** A 200 that S3 might send for an upload, with [eTag]; it expects a body of 2 MiB and more with 100 Continue. */
internal fun uploaded(eTag: String = "\"etag\"", bodySize: Long = 0): MockResponse = MockResponse.Builder()
    .code(200)
    .setHeader("ETag", eTag)
    .apply { if (bodySize >= 2 * MIB) add100Continue() }
    .build()

/** The payload of an aws-chunked request body: the chunks' data without their framing, signatures or trailers. */
internal fun awsChunkedPayload(encoded: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    var index = 0
    fun line(): String {
        val start = index
        while (!(encoded[index] == '\r'.code.toByte() && encoded[index + 1] == '\n'.code.toByte())) index++
        return String(encoded, start, index - start, Charsets.ISO_8859_1).also { index += 2 }
    }
    while (true) {
        val size = line().substringBefore(';').trim().toInt(16)
        if (size == 0) break
        out.write(encoded, index, size)
        index += size + 2
    }
    return out.toByteArray()
}

/** The payload a request carried: decoded from aws-chunked when it was, else its body as it was sent. */
internal fun RecordedRequest.payload(): ByteArray {
    val body = body?.toByteArray() ?: ByteArray(0)
    return if (headers["Content-Encoding"]?.contains("aws-chunked") == true) awsChunkedPayload(body) else body
}
