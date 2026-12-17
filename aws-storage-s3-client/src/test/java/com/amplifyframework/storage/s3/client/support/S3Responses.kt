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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.abortMultipartUpload
import aws.sdk.kotlin.services.s3.completeMultipartUpload
import aws.sdk.kotlin.services.s3.copyObject
import aws.sdk.kotlin.services.s3.deleteObject
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.listObjectsV2
import aws.sdk.kotlin.services.s3.model.CompletedMultipartUpload
import aws.sdk.kotlin.services.s3.model.CompletedPart
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.retries.delay.DelayProvider
import aws.smithy.kotlin.runtime.retries.delay.ExponentialBackoffWithJitter
import kotlinx.coroutines.CompletableDeferred

/** S3's error body, as S3 sends it, with the request IDs `REQXML` and `HOSTXML`; [extra] goes before them. */
internal fun s3ErrorXml(code: String, message: String, region: String? = null, extra: String = ""): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>$code</Code><Message>$message</Message>" +
        region?.let { "<Region>$it</Region>" }.orEmpty() + extra + "<RequestId>REQXML</RequestId>" +
        "<HostId>HOSTXML</HostId></Error>"

/** A response as an engine hands it to the SDK: [status], S3's request ID headers, [headers] and [body], if any. */
internal fun s3Response(status: Int, body: String? = null, headers: Map<String, String> = emptyMap()): HttpResponse =
    HttpResponse(
        HttpStatusCode.fromValue(status),
        Headers {
            append("x-amz-request-id", "REQHDR")
            append("x-amz-id-2", "HOSTHDR")
            headers.forEach { (name, value) -> append(name, value) }
        },
        body?.let { HttpBody.fromBytes(it.encodeToByteArray()) } ?: HttpBody.Empty
    )

/** S3's 200 answer to a DeleteObjects, whose DeleteResult holds [elements] as given, raw line ends included. */
internal fun s3DeleteResult(elements: String): HttpResponse = s3Response(
    200,
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<DeleteResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
        "$elements</DeleteResult>"
)

/**
 * A bodiless response whose header names keep the case they were sent in, as the OkHttp engine's adapter reports them;
 * the SDK's own Headers, which [s3Response] builds, reports every name in lowercase.
 */
internal fun s3ResponseWithNamesAsSent(status: Int, vararg headers: Pair<String, String>): HttpResponse =
    HttpResponse(HttpStatusCode.fromValue(status), NamesAsSent(listOf("x-amz-request-id" to "REQHDR") + headers))

// Each name as sent, and looked up in any case.
private class NamesAsSent(private val headers: List<Pair<String, String>>) : Headers {
    override val caseInsensitiveName: Boolean = true

    override fun getAll(name: String): List<String>? =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }.ifEmpty { null }

    override fun names(): Set<String> = headers.mapTo(LinkedHashSet()) { it.first }

    override fun entries(): Set<Map.Entry<String, List<String>>> = headers.groupBy({ it.first }, { it.second }).entries

    override fun contains(name: String): Boolean = getAll(name) != null

    override fun isEmpty(): Boolean = headers.isEmpty()
}

/** An SDK call that the error tests make through a real SDK client, for [KEY] in the test bucket. */
internal enum class S3Call {
    HEAD,
    GET,
    LIST,
    COPY,
    PUT,
    ABORT,
    COMPLETE,
    DELETE;

    /** Sends this call through [client]; it returns only if S3 answered with success. */
    suspend fun send(client: S3Client, key: String = KEY, bucket: String = testConfiguration.bucket) {
        when (this) {
            HEAD -> client.headObject {
                this.bucket = bucket
                this.key = key
            }
            GET -> client.getObject(
                GetObjectRequest {
                    this.bucket = bucket
                    this.key = key
                }
            ) { }
            LIST -> client.listObjectsV2 {
                this.bucket = bucket
                prefix = key
            }
            COPY -> client.copyObject {
                this.bucket = bucket
                this.key = key
                copySource = "$bucket/source.txt"
            }
            PUT -> client.putObject {
                this.bucket = bucket
                this.key = key
                body = ByteStream.fromString("hello")
            }
            ABORT -> client.abortMultipartUpload {
                this.bucket = bucket
                this.key = key
                uploadId = "upload-1"
            }
            COMPLETE -> client.completeMultipartUpload {
                this.bucket = bucket
                this.key = key
                uploadId = "upload-1"
                multipartUpload = CompletedMultipartUpload {
                    parts = listOf(
                        CompletedPart {
                            partNumber = 1
                            eTag = "\"part-1\""
                        }
                    )
                }
            }
            DELETE -> client.deleteObject {
                this.bucket = bucket
                this.key = key
            }
        }
    }

    companion object {
        /** The key the calls name unless a test passes its own. */
        const val KEY = "a.txt"
    }
}

/**
 * The SDK's own backoff without jitter, so a retry always waits (1 s for throttling), which first completes [entered],
 * so a test can act while a retry waits; full jitter can round a wait down to 0 ms, which doesn't suspend.
 */
internal class SignallingBackoff(
    private val delegate: DelayProvider = ExponentialBackoffWithJitter { jitter = 0.0 }
) : DelayProvider by delegate {
    val entered = CompletableDeferred<Int>()

    override suspend fun backoff(attempt: Int) {
        entered.complete(attempt)
        delegate.backoff(attempt)
    }
}
