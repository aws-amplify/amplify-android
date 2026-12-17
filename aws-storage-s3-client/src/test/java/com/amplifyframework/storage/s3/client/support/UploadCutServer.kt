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

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * An HTTP/1.1 server on 127.0.0.1 and an ephemeral port, for the one upload cut MockWebServer can't make: on its first
 * connection it answers the first request, then reads [cutAfter] bytes of the second one's body and closes, once; every
 * other request gets a 200 with an ETag. MockWebServer's body effect cuts every resend too (spike J2). Nothing here
 * bounds what the client writes before the cut, since a kernel's socket buffers can take a whole body (about 2.6 MB
 * on Linux's loopback): a test that needs the cut mid-body holds its writer with [holdingCounter].
 */
internal class UploadCutServer(val cutAfter: Long) : AutoCloseable {
    private val socket = ServerSocket().apply { bind(InetSocketAddress(LOOPBACK, 0), BACKLOG) }
    private val connections = AtomicInteger()
    private val cut = CountDownLatch(1)

    /** What each exchange did, in order, for a failing test's message. */
    val log = CopyOnWriteArrayList<String>()

    val port: Int
        get() = socket.localPort

    /** Whether the cut connection had closed within 10 s. */
    fun awaitCut(): Boolean = cut.await(CUT_WAIT_SECONDS, TimeUnit.SECONDS)

    /**
     * A counter for an upload of [limit] bytes that, once its count passes [cutAfter] by a margin wider than OkHttp's
     * buffers, holds the writer that counted it until the cut connection has closed, once: the pass the cut ends then
     * ends short of the body, which the client couldn't have queued whole. [late] is set if the cut took over 10 s.
     */
    fun holdingCounter(limit: Long, late: AtomicBoolean = AtomicBoolean()): RecordingCounter {
        val holding = AtomicBoolean()
        return RecordingCounter(limit) { count ->
            if (count >= cutAfter + HOLD_MARGIN && holding.compareAndSet(false, true) && !awaitCut()) late.set(true)
        }
    }

    init {
        check(socket.inetAddress.isLoopbackAddress) { "A test server must listen on the loopback interface only." }
        thread(isDaemon = true, name = "upload-cut-accept") {
            while (!socket.isClosed) {
                val accepted = runCatching { socket.accept() }.getOrNull() ?: break
                val index = connections.getAndIncrement()
                thread(isDaemon = true, name = "upload-cut-$index") { serve(accepted, index) }
            }
        }
    }

    private fun serve(connection: Socket, index: Int) = runCatching {
        connection.use {
            val input = BufferedInputStream(connection.getInputStream())
            val output = connection.getOutputStream()
            var exchange = 0
            while (true) {
                val head = readHead(input) ?: return@use
                val lines = head.split("\r\n")
                fun header(name: String) = lines.drop(1).firstOrNull {
                    it.substringBefore(':').trim().equals(name, ignoreCase = true)
                }?.substringAfter(':')?.trim()
                if (header("Expect").equals("100-continue", ignoreCase = true)) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                    output.flush()
                }
                if (index == 0 && exchange == 1) {
                    val read = readUpTo(input, cutAfter)
                    log += "connection $index exchange $exchange: read $read body bytes, then closed"
                    // Closed with the body's rest unread, so the client's next write fails, before a held writer goes on.
                    connection.close()
                    cut.countDown()
                    return@use
                }
                if (header("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true) {
                    readChunked(input)
                } else {
                    readUpTo(input, header("Content-Length")?.toLong() ?: 0)
                }
                log += "connection $index exchange $exchange: ${lines[0]}, answered 200"
                output.write(
                    "HTTP/1.1 200 OK\r\nETag: \"cut-$index-$exchange\"\r\nContent-Length: 0\r\n\r\n".toByteArray()
                )
                output.flush()
                exchange++
            }
        }
    }.onFailure { log += "connection $index: ${it.javaClass.simpleName}" }

    // The request's head, up to its blank line; null at the end of the stream.
    private fun readHead(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var last = 0
        while (true) {
            val next = input.read()
            if (next == -1) return null
            bytes.write(next)
            last = (last shl BYTE_BITS) or next
            if (last == CRLF_CRLF) return bytes.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n")
        }
    }

    // Reads and drops up to [count] bytes; the number read.
    private fun readUpTo(input: InputStream, count: Long): Long {
        val buffer = ByteArray(BUFFER)
        var read = 0L
        while (read < count) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), count - read).toInt())
            if (n == -1) break
            read += n
        }
        return read
    }

    // An HTTP/1.1 chunked body, without its framing.
    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input).substringBefore(';').trim().toInt(HEX)
            if (size == 0) {
                // The trailers, up to the blank line that ends them.
                do {
                    val trailer = readLine(input)
                } while (trailer.isNotEmpty())
                return out.toByteArray()
            }
            val chunk = ByteArray(size)
            var read = 0
            while (read < size) read += input.read(chunk, read, size - read).also { check(it != -1) }
            out.write(chunk)
            readLine(input)
        }
    }

    private fun readLine(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            check(next != -1) { "The body ended early." }
            if (next == '\n'.code) return bytes.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r")
            bytes.write(next)
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val BACKLOG = 50
        const val BUFFER = 64 * 1024
        const val CUT_WAIT_SECONDS = 10L

        // Over the bytes okio's two buffered sinks can hold unwritten, two 8 KiB segments each.
        const val HOLD_MARGIN = 64 * 1024L
        const val BYTE_BITS = 8
        const val CRLF_CRLF = 0x0d0a0d0a
        const val HEX = 16
    }
}
