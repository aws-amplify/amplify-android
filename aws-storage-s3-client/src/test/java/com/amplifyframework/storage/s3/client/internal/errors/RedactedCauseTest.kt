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

import io.kotest.assertions.throwables.shouldThrow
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
import org.junit.Test

class RedactedCauseTest {
    // A foreign message as a JDK file error writes it, naming a local path, an identity ID and a key.
    private val secret = "/data/user/0/com.example/files/private/us-east-1:abcd/photo.jpg"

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
    fun `it holds the original only in memory`() {
        // Given
        val original = IOException(secret)
        val cause = RedactedCause(original)

        // When: it is serialized and read back, as a crash reporter or a Bundle could
        val bytes = ByteArrayOutputStream().also { buffer -> ObjectOutputStream(buffer).use { it.writeObject(cause) } }
        val copy = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
            .shouldBeInstanceOf<RedactedCause>()

        // Then: the original stays in this one, and the copy keeps only the class name and frames
        cause.original() shouldBeSameInstanceAs original
        String(bytes.toByteArray(), Charsets.ISO_8859_1) shouldNotContain secret
        copy.original().shouldBeNull()
        copy.className shouldBe "java.io.IOException"
        copy.stackTrace.toList() shouldBe original.stackTrace.toList()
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

        // Then: only the class name is one, so serializing an exception can't carry the original's text
        getters.map { it.name } shouldBe listOf("getClassName")
        type.fields.toList() shouldBe emptyList()
    }

    @Test
    fun `it renders none of the original's own causes and takes no cause later`() {
        // Given: an error whose own cause names the path
        val original = IOException("Read failed.", IllegalStateException(secret))

        // When
        val cause = RedactedCause(original)

        // Then: no chain hangs from it, and none can be attached
        cause.cause.shouldBeNull()
        cause.stackTraceToString() shouldNotContain secret
        shouldThrow<IllegalStateException> { cause.initCause(original) }
    }
}
