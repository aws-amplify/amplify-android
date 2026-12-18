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
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File
import org.junit.Test

/**
 * The README against code that compiles: each block is Kotlin or TypeScript, each Kotlin sample but the Gradle ones is
 * a `region README` of the device tests' ReadmeSamples.kt, which `assembleDebugAndroidTest` compiles, and each link
 * within it names a heading or a file.
 */
class ReadmeSamplesTest {

    @Test
    fun `every Kotlin sample in the README is a compiled sample, in order`() {
        // Given: the README, and the samples; unit tests run with the module directory as the working directory
        val readme = File("README.md").readLines()
        val samples = File(SAMPLES).readLines()

        // When: the README's blocks, its Kotlin ones less the Gradle files, and the samples' regions, each de-indented
        val fenced = fencedBlocks(readme)
        val blocks = fenced.filter { (language, _) -> language == "kotlin" }
            .map { (_, lines) -> lines }
            .filterNot { it.firstOrNull()?.startsWith("// build.gradle.kts") == true }
        val regions = regions(samples)

        // Then: no block is in another language or fenced where this parse can't see it, so none escapes the check,
        // and the same samples, in the same order
        withClue("fence a Kotlin sample as ```kotlin, so that it is checked against a compiled region") {
            fenced.map { (language, _) -> language }.filterNot { it in LANGUAGES }.shouldBeEmpty()
            readme.filter { UNPARSED_FENCE.containsMatchIn(it) }.shouldBeEmpty()
        }
        regions.shouldNotBeEmpty()
        blocks shouldBe regions
    }

    @Test
    fun `every link within the README names one of its headings or a file beside it`() {
        // Given: the README's headings and links, outside its code blocks
        val readme = proseLines(File("README.md").readLines())
        val headings = readme.filter { it.startsWith("#") }.map { anchor(it.trimStart('#').trim()) }
        val targets = Regex("""\]\(([^)]+)\)""").findAll(readme.joinToString("\n")).map { it.groupValues[1] }.toList()

        // When: the links to a heading of its own, and those to a file, relative to the module directory
        val anchors = targets.filter { it.startsWith("#") }.map { it.drop(1) }
        val files = targets.filterNot { it.startsWith("#") || SCHEME.containsMatchIn(it) }

        // Then: the headings are unique, so no anchor gets a suffix, each anchor names one, and each file exists
        headings.shouldBeUnique()
        anchors.shouldNotBeEmpty()
        anchors.filterNot { it in headings }.shouldBeEmpty()
        files.filterNot { File(it.substringBefore('#')).isFile }.shouldBeEmpty()
    }

    @Test
    fun `the unparsed-fence pattern finds each fence GitHub renders that the parse doesn't open`() {
        // Given: fences fencedBlocks doesn't open, a tilde one, ones in a blockquote and ones on a list item's marker
        // line, nested too; and fences it opens, at a line's start or indented in a list item, and a line that only
        // looks like one
        val unparsed = listOf(
            "~~~kotlin",
            "> ```kotlin",
            ">```kotlin",
            "> > ```kotlin",
            "- ```kotlin",
            "* ```kotlin",
            "+ ```kotlin",
            "1. ```kotlin",
            "1) ```kotlin",
            "  - ```kotlin",
            "> - ```kotlin"
        )
        val others = listOf("```kotlin", "  ```kotlin", "```", "-- ```kotlin")

        // Then: the pattern matches each of the first, and none of the others
        unparsed.filterNot { UNPARSED_FENCE.containsMatchIn(it) }.shouldBeEmpty()
        others.filter { UNPARSED_FENCE.containsMatchIn(it) }.shouldBeEmpty()
    }

    private companion object {
        const val SAMPLES = "src/androidTest/java/com/amplifyframework/storage/s3/client/readme/ReadmeSamples.kt"

        // The fences' languages: Kotlin, checked against the samples, and the backend's TypeScript.
        val LANGUAGES = setOf("kotlin", "ts")

        // A fence GitHub renders that fencedBlocks doesn't open: a tilde one, or one after a blockquote or list marker.
        val UNPARSED_FENCE = Regex("""^\s*(?:>\s*|(?:[-*+]|\d+[.)])\s+)+(```|~~~)|^\s*~~~""")

        // A link with a scheme, such as https:, which names no file of the module.
        val SCHEME = Regex("^[a-z][a-z0-9+.-]*:")

        // Each fenced block's language and its lines, less the fence's indentation, as in a list item.
        fun fencedBlocks(lines: List<String>): List<Pair<String, List<String>>> {
            val blocks = mutableListOf<Pair<String, List<String>>>()
            var block: MutableList<String>? = null
            var language = ""
            var indent = 0
            for (line in lines) {
                val open = block
                when {
                    open == null -> if (line.trim().startsWith("```")) {
                        block = mutableListOf()
                        language = line.trim().removePrefix("```").trim()
                        indent = line.length - line.trimStart().length
                    }
                    line.trim() == "```" -> {
                        blocks += language to open
                        block = null
                    }
                    else -> open += line.drop(minOf(indent, line.length - line.trimStart().length))
                }
            }
            return blocks
        }

        // The lines of each `// region README` … `// endregion`, less their common indentation.
        fun regions(lines: List<String>): List<List<String>> {
            val regions = mutableListOf<List<String>>()
            var region: MutableList<String>? = null
            for (line in lines) {
                val open = region
                when {
                    line.trim() == "// region README" -> region = mutableListOf()
                    open == null -> Unit
                    line.trim() == "// endregion" -> {
                        regions += deindent(open)
                        region = null
                    }
                    else -> open += line
                }
            }
            return regions
        }

        fun deindent(lines: List<String>): List<String> {
            val indent = lines.filter { it.isNotBlank() }.minOf { line -> line.takeWhile { it == ' ' }.length }
            return lines.map { if (it.isBlank()) "" else it.substring(indent).trimEnd() }
        }

        // The lines outside fenced code blocks.
        fun proseLines(lines: List<String>): List<String> {
            var fenced = false
            return lines.filter { line ->
                val fence = line.trimStart().startsWith("```")
                if (fence) fenced = !fenced
                !fenced && !fence
            }
        }

        // GitHub's anchor for a heading: lower case, only letters, digits, hyphens and underscores, spaces as hyphens.
        fun anchor(heading: String): String =
            heading.lowercase().filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.replace(' ', '-')
    }
}
