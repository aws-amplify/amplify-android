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

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import java.io.File
import org.junit.Test

/**
 * The README's install lines against the release lane, which sets their version at each release only in the READMEs
 * its Fastfile lists, with its own pattern, so a line naming an artifact that it can't set, or whose text after the
 * version it would drop, fails here rather than at a release.
 */
class InstallSnippetTest {

    @Test
    fun `the release lane sets the version of every install line`() {
        // Given: the README, which unit tests read from the module directory
        val readme = File("README.md").readText()

        // When: the lane's update_docs sets a new version, as it does for a README with an `implementation(` line
        val released = LANE.replace(readme) { "implementation(\"com.amplifyframework:${it.groupValues[1]}:9.99.0\")" }

        // Then: it rewrote every line naming an artifact, quoted or not, and nothing else; each was a whole install
        // line, so only its version changed, and is one at exactly the new version, this module's among them
        readme shouldContain "implementation("
        val changed = readme.lines().zip(released.lines()).filter { (before, after) -> before != after }
        changed.shouldNotBeEmpty()
        changed.map { (before, _) -> before } shouldBe readme.lines().filter { "com.amplifyframework:" in it }
        released.lines().size shouldBe readme.lines().size
        // The lane's pattern runs to the line's end, so it drops what follows the version, or mangles it at a colon.
        changed.forEach { (before, _) -> before.trim() shouldMatch SOURCE_LINE }
        changed.forEach { (_, after) -> after.trim() shouldMatch INSTALL_LINE }
        changed.map { (_, after) -> after.trim() } shouldContain
            "implementation(\"com.amplifyframework:aws-storage-s3-client:9.99.0\")"
    }

    @Test
    fun `the release lane's list of READMEs names this one`() {
        // Given: the Fastfile, from the repository's root
        val fastfile = File("../scripts/fastlane/Fastfile").readLines()

        // When: the doc files of the Amplify Android release, whose version this module's README pins
        val release = fastfile.indexOfFirst { "release_tag_prefix: 'release_v'," in it }
        val docFiles = fastfile.drop(release).first { "doc_files_to_update:" in it }

        // Then
        docFiles shouldContain "\"#{project_root}/aws-storage-s3-client/README.md\""
    }

    private companion object {
        // AndroidAppsFastfile's update_docs pattern for a README with `implementation(`, with this repo's Maven group.
        val LANE = Regex("implementation\\W\"com.amplifyframework:(.*):(.*)")

        // An install line with the placeholder or a released version, and nothing after it.
        val SOURCE_LINE = Regex("implementation\\(\"com\\.amplifyframework:[a-z0-9-]+:[^\":]+\"\\)")

        val INSTALL_LINE = Regex("implementation\\(\"com\\.amplifyframework:[a-z0-9-]+:9\\.99\\.0\"\\)")
    }
}
