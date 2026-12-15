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
package com.amplifyframework.storage.s3.client.internal.errors

import aws.sdk.kotlin.services.s3.model.S3ErrorMetadata
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.lang.reflect.Modifier
import java.net.SocketTimeoutException
import org.junit.Test

class RedactedCauseTest {
    // A foreign message as a JDK file error writes it, naming a local path, an identity ID and a key.
    private val secret = "/data/user/0/com.example/files/private/us-east-1:abcd/photo.jpg"

    // S3's same-account AccessDenied message, which names the object's ARN.
    private val s3Message = "User: arn:aws:sts::123456789012:assumed-role/authRole/CognitoIdentityCredentials is not " +
        "authorized to perform: s3:GetObject on resource: \"arn:aws:s3:::my-bucket/private/us-east-1:abcd/photo.jpg\""

    // An S3 error as the SDK builds it: S3's message, a response with [status], S3's code and both request IDs, and no
    // retryable mark, which the SDK never sets on S3's errors.
    @OptIn(InternalApi::class)
    private fun s3Error(status: HttpStatusCode, code: String) = S3Exception(s3Message).apply {
        with(sdkErrorMetadata.attributes) {
            set(ServiceErrorMetadata.ProtocolResponse, HttpResponse(status))
            set(ServiceErrorMetadata.ErrorCode, code)
            set(ServiceErrorMetadata.ErrorMessage, s3Message)
            set(ServiceErrorMetadata.RequestId, "REQ123")
            set(S3ErrorMetadata.RequestId2, "HOST456")
        }
    }

    @Test
    fun `it keeps the original's class name and stack trace and renders no message`() {
        // Given: an I/O error whose message names a path
        val original = IOException(secret)

        // When
        val cause = RedactedCause(original)

        // Then: the class name and frames are the original's, and nothing renders its message
        cause.className shouldBe "java.io.IOException"
        cause.stackTrace.toList() shouldBe original.stackTrace.toList()
        cause.message.shouldBeNull()
        cause.localizedMessage.shouldBeNull()
        cause.toString() shouldBe "RedactedCause(className=java.io.IOException)"
        cause.stackTraceToString() shouldNotContain secret
        cause.stackTraceToString() shouldContain "RedactedCause(className=java.io.IOException)"
    }

    @Test
    fun `an S3 error's surrogate keeps S3's status, code and request IDs, never its message`() {
        // Given: S3's AccessDenied, and a bodiless 403, whose code the SDK makes from the status
        val denied = s3Error(HttpStatusCode.Forbidden, "AccessDenied")
        val bodiless = s3Error(HttpStatusCode.Forbidden, "403: Forbidden")

        // When
        val deniedCause = RedactedCause(denied)
        val bodilessCause = RedactedCause(bodiless)

        // Then: the details are there, the code only when S3 sent one, no retryable flag the SDK didn't set, and S3's
        // message is nowhere
        deniedCause.statusCode shouldBe 403
        deniedCause.errorCode shouldBe "AccessDenied"
        deniedCause.requestId shouldBe "REQ123"
        deniedCause.extendedRequestId shouldBe "HOST456"
        deniedCause.retryable.shouldBeNull()
        deniedCause.httpErrorCode.shouldBeNull()
        deniedCause.toString() shouldBe "RedactedCause(className=aws.sdk.kotlin.services.s3.model.S3Exception, " +
            "statusCode=403, errorCode=AccessDenied, requestId=REQ123, extendedRequestId=HOST456)"
        bodilessCause.errorCode.shouldBeNull()
        bodilessCause.statusCode shouldBe 403
        listOf(deniedCause, bodilessCause).forEach { cause ->
            cause.stackTraceToString() shouldNotContain "not authorized"
            cause.stackTraceToString() shouldNotContain "us-east-1:abcd"
        }
    }

    @Test
    fun `an engine failure's surrogate keeps its HttpErrorCode and retryable flag, and redacts its causes`() {
        // Given: OkHttp's socket timeout, as the SDK wraps it, naming the request's URL
        val timeout = SocketTimeoutException("timeout reading https://my-bucket.s3.amazonaws.com/$secret")
        val original = HttpException(timeout, HttpErrorCode.SOCKET_TIMEOUT, retryable = true)

        // When
        val cause = RedactedCause(original)

        // Then: the engine's details, then a surrogate of the I/O error, and no URL anywhere
        cause.className shouldBe HttpException::class.java.name
        cause.httpErrorCode shouldBe "SOCKET_TIMEOUT"
        cause.retryable shouldBe true
        cause.statusCode.shouldBeNull()
        val inner = cause.cause.shouldBeInstanceOf<RedactedCause>()
        inner.className shouldBe "java.net.SocketTimeoutException"
        inner.retryable.shouldBeNull()
        inner.original() shouldBeSameInstanceAs timeout
        inner.stackTrace.toList() shouldBe timeout.stackTrace.toList()
        cause.stackTraceToString() shouldContain "Caused by: RedactedCause(className=java.net.SocketTimeoutException)"
        cause.stackTraceToString() shouldNotContain secret
    }

    @Test
    fun `a cause chain gets at most MAX_DEPTH surrogates, a cycle included`() {
        // Given: a chain longer than the bound, and two errors that are each other's cause
        val long = (1..20).fold(IOException("0 $secret")) { inner, n -> IOException("$n $secret", inner) }
        val first = IllegalStateException(secret)
        val second = IllegalArgumentException(secret, first)
        first.initCause(second)

        // When
        val surrogates = listOf(RedactedCause(long), RedactedCause(first)).map { cause ->
            generateSequence<Throwable>(cause) { it.cause }.toList()
        }

        // Then: each chain stops after MAX_DEPTH surrogates, every one of them redacted
        surrogates.forEach { chain ->
            chain shouldHaveSize RedactedCause.MAX_DEPTH
            chain.forEach { it.shouldBeInstanceOf<RedactedCause>().message.shouldBeNull() }
        }
        surrogates[1].map { (it as RedactedCause).className }.take(2) shouldBe
            listOf("java.lang.IllegalStateException", "java.lang.IllegalArgumentException")
    }

    @Test
    fun `it holds the original only in memory`() {
        // Given: an error whose cause names the path too
        val original = IOException(secret, IllegalStateException(secret))
        val cause = RedactedCause(original)

        // When: it is serialized and read back, as a crash reporter or a Bundle could
        val bytes = ByteArrayOutputStream().also { buffer -> ObjectOutputStream(buffer).use { it.writeObject(cause) } }
        val copy = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
            .shouldBeInstanceOf<RedactedCause>()

        // Then: the original stays in this one, and the copy keeps only the class names and frames
        cause.original() shouldBeSameInstanceAs original
        String(bytes.toByteArray(), Charsets.ISO_8859_1) shouldNotContain secret
        copy.original().shouldBeNull()
        copy.className shouldBe "java.io.IOException"
        copy.stackTrace.toList() shouldBe original.stackTrace.toList()
        copy.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
    }

    @Test
    fun `no getter or public field hands out the original`() {
        // Given: its own public members that a bean serializer such as Jackson reads, beyond Throwable's
        val type = RedactedCause::class.java
        val getters = type.declaredMethods.filter { method ->
            Modifier.isPublic(method.modifiers) &&
                !method.isSynthetic &&
                method.parameterCount == 0 &&
                (method.name.startsWith("get") || method.name.startsWith("is"))
        }

        // Then: they are the non-identifying details, none a throwable, so serializing an exception can't carry the
        // original's text; no instance field is public
        getters.map { it.name }.toSet() shouldBe setOf(
            "getClassName",
            "getStatusCode",
            "getErrorCode",
            "getRequestId",
            "getExtendedRequestId",
            "getHttpErrorCode",
            "getRetryable"
        )
        getters.filter { Throwable::class.java.isAssignableFrom(it.returnType) } shouldBe emptyList()
        type.fields.filterNot { Modifier.isStatic(it.modifiers) } shouldBe emptyList()
    }

    @Test
    fun `its own cause is a surrogate of the original's, and it takes no cause later`() {
        // Given: an error whose own cause names the path, and one without a cause
        val original = IOException("Read failed.", IllegalStateException(secret))
        val alone = IOException(secret)

        // When
        val cause = RedactedCause(original)
        val aloneCause = RedactedCause(alone)

        // Then: the chain is surrogates, without the inner message, and no cause can be attached to either
        cause.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
        cause.stackTraceToString() shouldNotContain secret
        aloneCause.cause.shouldBeNull()
        shouldThrow<IllegalStateException> { cause.initCause(original) }
        shouldThrow<IllegalStateException> { aloneCause.initCause(original) }
    }
}
