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

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import java.io.File
import org.junit.Test

/**
 * The release guard for not-yet-implemented stubs: one scan of the module's main sources, code and comments, so no
 * stub comes back through a call, a helper, an error type, Kotlin's `TODO()` or a stub's message in other words.
 */
class NotYetImplementedGuardTest {

    @Test
    fun `no stub is left in the sources`() {
        // Given: every Kotlin file under src/main; unit tests run with the module directory as the working directory
        val files = File("src/main").walk().filter { it.isFile && it.extension == "kt" }.toList()

        // When: each match of the stub pattern, with its file's path under the client's package
        val found = files.flatMap { file ->
            val path = file.relativeTo(PACKAGE_DIRECTORY).invariantSeparatorsPath
            STUB.findAll(file.readText()).map { path to it.value }.toList()
        }

        // Then: the scan reached the sources, and matched nothing
        files.map { it.name } shouldContain "AmplifyS3Client.kt"
        files.size shouldBeGreaterThanOrEqual SCANNED_FILES
        withClue("a not-yet-implemented stub is back; reword the comment if it isn't a stub") {
            found.shouldBeEmpty()
        }
    }

    @Test
    fun `the stub pattern finds a stub in every shape one could come back in`() {
        // Given: a stub as a re-declared or renamed helper, a call with a literal, a name or a function's name, error
        // types, prefixed ones too, Kotlin's own stubs, and stub messages in other words, one split across lines; and
        // text that only looks like one
        val stubs = listOf(
            "internal fun notYetImplemented(api: String) = AmplifyS3UnknownException(api, api)",
            "throw notYetImplemented(\"uploadData\")",
            "throw notYetImplemented(name)",
            "throw notYetImplemented(::uploadData.name)",
            "val notYetImplemented = AmplifyS3UnknownException(\"\", \"\")",
            "throw notImplemented()",
            "class NotYetImplementedException : Exception()",
            "class S3NotImplementedException : Exception()",
            "class S3UnimplementedException : Exception()",
            "TODO()",
            "TODO(\"uploadData\")",
            "throw NotImplementedError(\"uploadData\")",
            "\"\$api is not implemented yet.\"",
            "\"\$api is not yet implemented.\"",
            "\"\$api isn't implemented.\"",
            "\"\$api isn’t implemented.\"",
            "\"\$api hasn't been implemented.\"",
            "\"\"\"\n    \$api is not\n    implemented.\n\"\"\"",
            "\"not_yet_implemented\"",
            "// A not-yet-implemented stub.",
            "error(\"unimplemented\")"
        )
        val others = listOf(
            "// The default implementation runs on the pump.",
            "// S3-compatible endpoints that don't implement acceleration refuse it.",
            "val todo = mutableListOf<String>()"
        )

        // Then: the pattern matches every stub, and none of the others
        stubs.filterNot { STUB.containsMatchIn(it) }.shouldBeEmpty()
        others.filter { STUB.containsMatchIn(it) }.shouldBeEmpty()
    }

    private companion object {
        // Swift's stub pattern as built (its NotYetImplementedGuardTests), with Kotlin's TODO( added.
        val STUB = Regex(
            """(not|n['’]t)[\s_-]*(yet[\s_-]*)?(been[\s_-]*)?implemented|unimplemented|\bTODO\(""",
            RegexOption.IGNORE_CASE
        )

        val PACKAGE_DIRECTORY = File("src/main/java/com/amplifyframework/storage/s3/client")

        // The Kotlin files under src/main when every API is real; fewer means the scan missed some.
        const val SCANNED_FILES = 135
    }
}
