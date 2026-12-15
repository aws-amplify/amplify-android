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
package com.amplifyframework.storage.s3.client

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File
import org.junit.Test

/**
 * Every public top-level declaration of the client package carries `@ExperimentalAmplifyApi` until GA. Its retention
 * is BINARY, so reflection can't see it: this scans the sources, as Swift's guard tests do.
 */
class ExperimentalMarkerGuardTest {

    @Test
    fun `every public top-level declaration is experimental`() {
        // Given: the public package's sources; unit tests run with the module directory as the working directory
        val sources = File("src/main/java/com/amplifyframework/storage/s3/client")
            .listFiles { file -> file.extension == "kt" }
            .orEmpty()
        sources.toList().shouldNotBeEmpty()

        // When: each top-level declaration that isn't internal or private, with the line above it
        val declarations = sources.flatMap { file ->
            val lines = file.readLines()
            lines.indices
                .filter { declaration.matches(lines[it]) }
                .map { Triple(file.name, it + 1, lines.getOrNull(it - 1)?.trim()) }
        }
        val unmarked = declarations.filterNot { it.third == "@ExperimentalAmplifyApi" }

        // Then: pinned so the scan can't silently match nothing; a new public type updates the count deliberately
        declarations.size shouldBe 48
        unmarked.shouldBeEmpty()
    }

    @Test
    fun `the scan sees every form of public top-level declaration`() {
        // Given: one line per declaration form and modifier, and lines that aren't public top-level declarations
        val public = listOf(
            "class A", "public class A", "final class A", "open class A", "abstract class A", "sealed class A",
            "data class A(val a: Int)", "enum class A", "annotation class A", "value class A(val a: Int)",
            "interface A", "sealed interface A", "fun interface A", "object A", "data object A", "typealias A = Int",
            "fun a() = 1", "fun <T> a(t: T) = t", "suspend fun a() = 1", "inline fun a() = 1",
            "operator fun A.plus(b: A) = b", "infix fun A.and(b: A) = b", "tailrec fun a(): Int = a()",
            "external fun a()", "val a = 1", "const val A = 1", "var a = 1", "lateinit var a: String"
        )
        val other = listOf(
            "internal class A",
            "private fun a() = 1",
            "protected val a = 1",
            "    fun a() = 1",
            "constructor(",
            "@ExperimentalAmplifyApi",
            "// class A",
            " * class A"
        )

        // Then: every public form is scanned, and nothing else is
        public.filterNot { declaration.matches(it) }.shouldBeEmpty()
        other.filter { declaration.matches(it) }.shouldBeEmpty()
    }

    private companion object {
        // Any run of modifiers but internal, private and protected, then a declaration keyword, at column 0.
        val declaration = Regex(
            "^(?:(?:public|final|open|abstract|sealed|data|enum|value|annotation|inline|suspend|operator|infix|" +
                "tailrec|external|const|lateinit|expect|actual|fun) )*" +
                "(?:class|interface|object|typealias|fun|val|var) .*"
        )
    }
}
