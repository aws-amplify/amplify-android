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

import android.content.Context
import android.content.res.Resources
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

private const val REGENERATE = "Regenerate amplify_outputs.json from your Amplify backend."
private const val NOT_JSON = "amplify_outputs.json is not a valid JSON object."
private const val GEN1 = "amplify_outputs.json (an amplifyconfiguration.json) is a Gen1 configuration, " +
    "which AmplifyS3Client does not support."
private const val GEN1_SUGGESTION = "Use the Gen2 amplify_outputs.json from your Amplify backend, " +
    "or build an AmplifyS3ClientConfiguration in code."
private const val RESOURCE_ID = 0x7f0e0001

// An AppSync API key, which amplify_outputs.json can hold and the platform's and the parser's messages can quote.
private const val API_KEY = "da2-exampleapikey0123456789"

private val USER_AGENT = "UserAgent" to "\"aws-amplify-cli/2.0\""
private val VERSION = "Version" to "\"1.0\""

/**
 * Reads amplify_outputs as Swift's AmplifyS3ClientConfigurationOutputsTests.swift does, with its documents and texts,
 * plus the raw-resource overload and the fixture files shared with Swift.
 */
@OptIn(ExperimentalAmplifyApi::class)
class AmplifyS3ClientConfigurationOutputsTest {
    private val photosInfo = S3BucketInfo("my-photos", "eu-west-1")
    private val withPhotos = AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket", mapOf("photos" to photosInfo))

    @Test
    fun `the default bucket is read from the storage section`() {
        // Given: a Gen2 file with only the default bucket
        val json = gen2(storage())

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(json)

        // Then: its region and bucket, and no named buckets
        configuration shouldBe AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket")
    }

    @Test
    fun `named buckets are keyed by their friendly name, and their paths are ignored`() {
        // Given: buckets listing the default bucket and a second one, each with paths
        val buckets = """
            [{"name": "default", "bucket_name": "my-app-bucket", "aws_region": "us-east-1",
              "paths": {"public/*": {"guest": ["get"]}}},
             {"name": "photos", "bucket_name": "my-photos", "aws_region": "eu-west-1",
              "paths": {"photos/*": {"authenticated": ["get"]}}}]
        """

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(gen2(storage(buckets = buckets)))

        // Then
        configuration.buckets shouldBe mapOf(
            "default" to S3BucketInfo("my-app-bucket", "us-east-1"),
            "photos" to photosInfo
        )
    }

    @Test
    fun `absent, null or empty buckets give no named buckets`() {
        // Given: a file without buckets, one with "buckets": null, and one with "buckets": []
        val files = listOf(gen2(storage()), gen2(storage(buckets = "null")), gen2(storage(buckets = "[]")))

        // When / Then: each loads with no named buckets, as Swift's loader does; Android V2 refuses a null buckets
        files.forEach { json ->
            withClue(json) { AmplifyS3ClientConfiguration.fromAmplifyOutputs(json).buckets shouldBe emptyMap() }
        }
    }

    @Test
    fun `a missing or null required key is named by its path`() {
        // Given: storage sections without, or with a null, aws_region or bucket_name
        val cases = listOf(
            storage(region = null) to "storage.aws_region",
            storage(region = "null") to "storage.aws_region",
            storage(bucket = null) to "storage.bucket_name",
            storage(bucket = "null") to "storage.bucket_name"
        )

        // When / Then: each is refused naming the key, never its value, and suggesting to regenerate the file
        cases.forEach { (storage, path) -> shouldRefuse(gen2(storage), "amplify_outputs.json is missing \"$path\".") }
    }

    @Test
    fun `a required key that isn't a string, or is empty, is named by its path`() {
        // Given: aws_region or bucket_name as a number, a boolean, an object, a list, an unquoted token (kotlinx's
        // tree reader keeps it as a non-string literal, where Swift's parser refuses the file), or an empty string
        val values = listOf("42", "true", "{}", "[\"us-east-1\"]", "us-east-1")

        // When / Then
        values.forEach { value ->
            shouldRefuse(gen2(storage(region = value)), "amplify_outputs.json has an invalid \"storage.aws_region\".")
            shouldRefuse(gen2(storage(bucket = value)), "amplify_outputs.json has an invalid \"storage.bucket_name\".")
        }
        shouldRefuse(gen2(storage(region = "\"\"")), "amplify_outputs.json has an empty \"storage.aws_region\".")
        shouldRefuse(gen2(storage(bucket = "\"\"")), "amplify_outputs.json has an empty \"storage.bucket_name\".")
    }

    @Test
    fun `values are kept as written, blank, padded or holding a tab`() {
        // Given: a blank region, a padded bucket and bucket name, and a tab, escaped in one value and raw in another,
        // which strict JSON and Swift's parser refuse but kotlinx keeps
        val buckets = "[${photos(name = "\" photos \"", bucketName = "\"\\tmy-photos\"", region = "\"eu-west-1\t\"")}]"
        val json = gen2(storage(region = "\" \"", bucket = "\" my-app-bucket \"", buckets = buckets))

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(json)

        // Then: the loader trims and refuses none of them, leaving that to the AmplifyS3Client constructor
        configuration shouldBe AmplifyS3ClientConfiguration(
            " ",
            " my-app-bucket ",
            mapOf(" photos " to S3BucketInfo("\tmy-photos", "eu-west-1\t"))
        )
    }

    @Test
    fun `invalid named buckets are named by their position and key`() {
        // Given: buckets that isn't a list, an entry that isn't an object, and entries whose name, bucket_name or
        // aws_region is missing, null, not a string, or empty
        val cases = listOf(
            "\"photos\"" to "has an invalid \"storage.buckets\"",
            "[${photos()}, \"archive\"]" to "has an invalid \"storage.buckets[1]\"",
            "[${photos(name = null)}]" to "is missing \"storage.buckets[0].name\"",
            "[${photos(name = "null")}]" to "is missing \"storage.buckets[0].name\"",
            "[${photos(name = "7")}]" to "has an invalid \"storage.buckets[0].name\"",
            "[${photos(name = "\"\"")}]" to "has an empty \"storage.buckets[0].name\"",
            "[${photos()}, ${photos(bucketName = null)}]" to "is missing \"storage.buckets[1].bucket_name\"",
            "[${photos(bucketName = "null")}]" to "is missing \"storage.buckets[0].bucket_name\"",
            "[${photos(bucketName = "3")}]" to "has an invalid \"storage.buckets[0].bucket_name\"",
            "[${photos(bucketName = "\"\"")}]" to "has an empty \"storage.buckets[0].bucket_name\"",
            "[${photos(region = null)}]" to "is missing \"storage.buckets[0].aws_region\"",
            "[${photos(region = "null")}]" to "is missing \"storage.buckets[0].aws_region\"",
            "[${photos(region = "5")}]" to "has an invalid \"storage.buckets[0].aws_region\"",
            "[${photos(region = "\"\"")}]" to "has an empty \"storage.buckets[0].aws_region\""
        )

        // When / Then: each is refused naming the failing key and its index
        cases.forEach { (buckets, problem) ->
            shouldRefuse(gen2(storage(buckets = buckets)), "amplify_outputs.json $problem.")
        }
    }

    @Test
    fun `the first failing key in Swift's order is the one named`() {
        // Given: storage sections with more than one bad key
        val cases = listOf(
            storage(region = null, bucket = null) to "is missing \"storage.aws_region\"",
            storage(bucket = "42", buckets = "\"photos\"") to "has an invalid \"storage.bucket_name\"",
            storage(buckets = "[{}]") to "is missing \"storage.buckets[0].name\"",
            storage(buckets = "[${photos(bucketName = null, region = null)}]") to
                "is missing \"storage.buckets[0].bucket_name\"",
            storage(buckets = "[${photos(region = null)}, \"archive\"]") to
                "is missing \"storage.buckets[0].aws_region\""
        )

        // When / Then: region, then bucket, then each entry in order, by name, bucket_name and aws_region
        cases.forEach { (storage, problem) -> shouldRefuse(gen2(storage), "amplify_outputs.json $problem.") }
    }

    @Test
    fun `two different buckets with one name are refused`() {
        // Given: buckets listing photos twice, with another bucket name or another region, as a backend.addOutput can
        val duplicates = listOf(photos(bucketName = "\"my-other-photos\""), photos(region = "\"us-west-2\""))

        // When / Then: each is refused naming the duplicate, since S3Bucket.fromOutputs would be ambiguous, and
        // suggesting distinct names rather than regenerating the file
        duplicates.forEach { duplicate ->
            shouldRefuse(
                gen2(storage(buckets = "[${photos()}, $duplicate]")),
                "amplify_outputs.json has two buckets named \"photos\" in \"storage.buckets\".",
                "Give each entry in storage.buckets its own name (check any backend.addOutput that adds buckets), " +
                    "or build an AmplifyS3ClientConfiguration in code."
            )
        }
    }

    @Test
    fun `a bucket listed twice identically is read once`() {
        // Given
        val json = gen2(storage(buckets = "[${photos()}, ${photos()}]"))

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(json)

        // Then
        configuration.buckets shouldBe mapOf("photos" to photosInfo)
    }

    @Test
    fun `a file that isn't a JSON object, or has no usable storage section, is refused`() {
        // Given: documents that aren't objects (Swift's parser refuses the scalar ones itself, with a cause), files
        // without storage or with a null one, and storage sections that aren't objects
        val notObjects = listOf("[]", "\"my-app-bucket\"", "42", "null")
        val withoutStorage = listOf(gen2(storage = null), gen2(storage = "null"))
        val invalidStorage = listOf(gen2("\"my-app-bucket\""), gen2("[]"), gen2("42"))

        // When / Then: each is refused saying what is wrong, with no cause
        notObjects.forEach { shouldRefuse(it, NOT_JSON) }
        withoutStorage.forEach {
            shouldRefuse(
                it,
                "amplify_outputs.json has no \"storage\" section.",
                "Add storage to your backend and regenerate amplify_outputs.json."
            )
        }
        invalidStorage.forEach { shouldRefuse(it, "amplify_outputs.json has an invalid \"storage\" section.") }
    }

    @Test
    fun `malformed JSON keeps the parser's error as a redacted cause`() {
        // Given: Swift's file without a comma, here also holding an API key, which the parser's own message quotes;
        // and an empty, an unclosed and a truncated document
        val missingComma = """
            {"version": "1.4", "data": {"api_key": "$API_KEY"},
             "storage": {"aws_region": "us-east-1" "bucket_name": "my-app-bucket"}}
        """.trimIndent()
        val others = listOf("", "{", "{\"version\": \"1.4\", \"storage\": {\"aws_region\": \"us-")

        // When
        val error = shouldRefuse(missingComma, NOT_JSON, cause = true)
        others.forEach { shouldRefuse(it, NOT_JSON, cause = true) }

        // Then: the cause keeps the parser error's class and frames, and nothing renders its message
        val cause = error.cause.shouldBeInstanceOf<RedactedCause>()
        val parserError = cause.original().shouldBeInstanceOf<SerializationException>()
        parserError.message.shouldNotBeNull() shouldContain API_KEY
        cause.className shouldBe parserError.javaClass.name
        cause.stackTrace.toList() shouldBe parserError.stackTrace.toList()
        cause.message.shouldBeNull()
        error.renderings().forEach { it shouldNotContain API_KEY }
        error.stackTraceToString() shouldContain "Caused by: RedactedCause(className=${cause.className})"
    }

    @Test
    fun `a Gen1 configuration is refused as Gen1, with or without a storage section`() {
        // Given: amplifyconfiguration.json files with storage under storage.plugins, with only auth, or with either
        // top-level Gen1 key alone, and a storage.plugins section without the top-level Gen1 keys
        val storagePlugins =
            """{"plugins": {"awsS3StoragePlugin": {"bucket": "my-app-bucket", "region": "us-east-1"}}}"""
        val authPlugins = """{"plugins": {"awsCognitoAuthPlugin": {"UserAgent": "aws-amplify-cli/0.1.0"}}}"""
        val files = listOf(
            jsonObject(USER_AGENT, VERSION, "storage" to storagePlugins),
            jsonObject(USER_AGENT, VERSION, "auth" to authPlugins),
            jsonObject(USER_AGENT, "auth" to authPlugins),
            jsonObject(VERSION, "auth" to authPlugins),
            jsonObject("storage" to storagePlugins)
        )

        // When / Then: each says Gen1 isn't supported, not that a Gen2 key or section is missing
        files.forEach { shouldRefuse(it, GEN1, GEN1_SUGGESTION) }
    }

    @Test
    fun `a Gen2 file with Gen1-looking keys is read as Gen2`() {
        // Given: Gen2 files that also have the top-level Gen1 keys (with a null version too), or a storage.plugins
        // object, complete or missing one key, and Gen2 files whose storage holds only plugins, with and without the
        // top-level keys
        val plugins = """{"awsS3StoragePlugin": {"bucket": "my-app-bucket"}}"""
        val complete = listOf(
            gen2(storage(), USER_AGENT, VERSION),
            jsonObject("version" to "null", USER_AGENT, VERSION, "storage" to storage()),
            gen2(storage(plugins = plugins))
        )
        val incomplete = listOf(
            gen2(storage(region = null), USER_AGENT, VERSION) to "storage.aws_region",
            gen2(storage(bucket = null), USER_AGENT, VERSION) to "storage.bucket_name",
            gen2(storage(region = null, plugins = plugins)) to "storage.aws_region",
            gen2(storage(bucket = null, plugins = plugins)) to "storage.bucket_name",
            gen2(jsonObject("plugins" to plugins)) to "storage.aws_region",
            gen2(jsonObject("plugins" to plugins), USER_AGENT, VERSION) to "storage.aws_region"
        )

        // When / Then: the complete ones load, and the others name their missing key rather than refusing the file as
        // Gen1, since its top-level version makes it Gen2
        complete.forEach { json ->
            withClue(json) { AmplifyS3ClientConfiguration.fromAmplifyOutputs(json).bucket shouldBe "my-app-bucket" }
        }
        incomplete.forEach { (json, path) -> shouldRefuse(json, "amplify_outputs.json is missing \"$path\".") }
    }

    @Test
    fun `a file without a version is Gen1 only if its storage has a plugins object and neither Gen2 key`() {
        // Given: files without a top-level version whose storage has both Gen2 keys, with or without plugins, one
        // key beside plugins, a plugins that isn't an object, or nothing
        val plugins = """{"awsS3StoragePlugin": {"bucket": "my-app-bucket"}}"""
        val complete = listOf(storage(), storage(plugins = plugins)).map { jsonObject("storage" to it) }
        val incomplete = listOf(
            storage(region = null, plugins = plugins) to "storage.aws_region",
            storage(bucket = null, plugins = plugins) to "storage.bucket_name",
            jsonObject("plugins" to "[]") to "storage.aws_region",
            jsonObject("plugins" to "null") to "storage.aws_region",
            "{}" to "storage.aws_region"
        ).map { (storage, path) -> jsonObject("storage" to storage) to path }

        // When / Then: the complete ones load, and the others name their missing key rather than refusing the file as
        // Gen1, since only a plugins object without aws_region and bucket_name marks storage as Gen1
        complete.forEach { json ->
            withClue(json) {
                AmplifyS3ClientConfiguration.fromAmplifyOutputs(json) shouldBe
                    AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket")
            }
        }
        incomplete.forEach { (json, path) -> shouldRefuse(json, "amplify_outputs.json is missing \"$path\".") }
    }

    @Test
    fun `keys outside the schema are ignored`() {
        // Given: a file with other sections, and extra keys in storage and in a bucket
        val storage = """
            {"aws_region": "us-east-1", "bucket_name": "my-app-bucket", "future_setting": true,
             "buckets": [{"name": "photos", "bucket_name": "my-photos", "aws_region": "eu-west-1", "future": 1}]}
        """
        val json = gen2(storage, "auth" to """{"aws_region": "us-east-1"}""", "custom" to """{"key": "value"}""")

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(json)

        // Then: the storage settings are read and the extra keys are ignored
        configuration shouldBe withPhotos
    }

    @Test
    fun `every schema version the reader was checked against reads alike, and the version's value isn't read`() {
        // Given: one storage section under versions 1 to 1.5, the schema versions the reader was checked against, and
        // under values no schema has (V2 refuses the number and the null): only the key's presence marks a Gen2 file
        val checked = listOf("1", "1.1", "1.2", "1.3", "1.4", "1.5").map { "\"$it\"" }
        val unread = listOf("\"2\"", "1", "null")

        // When / Then: each gives the same configuration
        (checked + unread).forEach { version ->
            val json = jsonObject("version" to version, "storage" to storage(buckets = "[${photos()}]"))
            withClue(json) { AmplifyS3ClientConfiguration.fromAmplifyOutputs(json) shouldBe withPhotos }
        }
    }

    @Test
    fun `a loaded configuration changes through toBuilder`() {
        // Given: a configuration read from a file with one named bucket
        val loaded = AmplifyS3ClientConfiguration.fromAmplifyOutputs(gen2(storage(buckets = "[${photos()}]")))

        // When: its region, bucket and buckets are changed through its builder
        val archive = S3BucketInfo("my-archive", "us-west-2")
        val edited = loaded.toBuilder()
            .region("us-west-2")
            .bucket("my-other-bucket")
            .buckets(loaded.buckets + ("archive" to archive))
            .build()

        // Then: the result holds the new values, and the loaded configuration is unchanged
        edited shouldBe AmplifyS3ClientConfiguration(
            "us-west-2",
            "my-other-bucket",
            mapOf("photos" to photosInfo, "archive" to archive)
        )
        loaded shouldBe withPhotos
    }

    @Test
    fun `the resource overload reads the raw resource, once, and closes it`() {
        // Given: a raw resource holding a Gen2 file
        val stream = ClosingAwareStream(gen2(storage(buckets = "[${photos()}]")).encodeToByteArray())
        val resources = rawResources(stream)

        // When
        val configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextWith(resources), RESOURCE_ID)

        // Then
        configuration shouldBe withPhotos
        verify(exactly = 1) { resources.openRawResource(RESOURCE_ID) }
        stream.closed shouldBe true
    }

    @Test
    fun `the resource overload applies the JSON rules`() {
        // Given: raw resources holding a Gen1 file and a Gen2 file without bucket_name
        val gen1 = jsonObject(USER_AGENT, VERSION, "storage" to "{}")
        val withoutBucket = gen2(storage(bucket = null))

        // When
        val errors = listOf(gen1, withoutBucket).map { json ->
            shouldThrow<AmplifyS3ConfigurationException> {
                AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextOpening(json.encodeToByteArray()), RESOURCE_ID)
            }
        }

        // Then: the same refusals as from the JSON text
        errors.map { it.message } shouldBe listOf(GEN1, "amplify_outputs.json is missing \"storage.bucket_name\".")
    }

    @Test
    fun `a missing resource ID is a configuration error`() {
        // Given: resources without the ID, whose error quotes a value, as the platform's does for a non-file resource
        val notFound = NotFound("File $API_KEY from resource ID #0x7f0e0001")
        val resources = mockk<Resources> { every { openRawResource(RESOURCE_ID) } throws notFound }

        // When
        val error = shouldThrow<AmplifyS3ConfigurationException> {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextWith(resources), RESOURCE_ID)
        }

        // Then: it says so, and its cause keeps the class but not the message
        error.message shouldBe "amplify_outputs.json was not found in the app's raw resources."
        error.recoverySuggestion shouldBe
            "Add amplify_outputs.json to res/raw and pass its ID, such as R.raw.amplify_outputs."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe NotFound::class.java.name
        error.renderings().forEach { it shouldNotContain API_KEY }
    }

    @Test
    fun `an unreadable resource is a configuration error, and its stream is closed`() {
        // Given: a raw resource whose read fails with an error naming a path
        val stream = FailingStream(IOException("Read of /data/app/com.example/base.apk failed"))

        // When
        val error = shouldThrow<AmplifyS3ConfigurationException> {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextWith(rawResources(stream)), RESOURCE_ID)
        }

        // Then
        error.message shouldBe "amplify_outputs.json could not be read."
        error.recoverySuggestion shouldBe "Ensure the file is present and readable."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.io.IOException"
        error.renderings().forEach { it shouldNotContain "/data/app" }
        stream.closed shouldBe true
    }

    @Test
    fun `a raw resource that isn't UTF-8 is not a valid JSON object`() {
        // Given: a file whose bucket name holds 0xFF, which no UTF-8 character has and a lenient decoder makes U+FFFD
        val bytes = gen2(storage(bucket = "\"my-app-bucket-X\"")).encodeToByteArray()
        bytes[bytes.indexOf('X'.code.toByte())] = 0xFF.toByte()

        // When
        val error = shouldThrow<AmplifyS3ConfigurationException> {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextOpening(bytes), RESOURCE_ID)
        }

        // Then: refused as Swift's parser refuses it, with the decoder's error as a redacted cause
        error.message shouldBe NOT_JSON
        error.recoverySuggestion shouldBe REGENERATE
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.nio.charset.MalformedInputException"
    }

    @Test
    fun `every shared fixture loads through both loaders as expected_json says`() {
        // Given: each fixture file and the outcome expected_json gives it
        val fixtures = sharedFixtures()

        // When / Then: its JSON text, and the same bytes as a raw resource, give that outcome
        fixtures.forEach { (file, expected) ->
            withClue(file) {
                val bytes = fixtureBytes(file)
                outcomeOf { AmplifyS3ClientConfiguration.fromAmplifyOutputs(bytes.decodeToString()) } shouldBe expected
                outcomeOf {
                    AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextOpening(bytes), RESOURCE_ID)
                } shouldBe expected
            }
        }
    }

    @Test
    fun `expected_json lists every fixture file once`() {
        // Given: the fixture files on the test classpath, and the files expected_json lists
        val directory = File(javaClass.classLoader!!.getResource("amplify-outputs").shouldNotBeNull().toURI())
        val files = directory.list().shouldNotBeNull().filter { it != "expected.json" }.sorted()
        val listed = sharedFixtures().map { it.first }

        // Then: the same 17 files, each listed once, so a new file can't go unchecked
        listed shouldBe listed.distinct()
        listed.sorted() shouldBe files
        files.size shouldBe 17
    }

    /** Asserts that [json] is refused with [message] and [suggestion], and has a cause only if [cause]. */
    private fun shouldRefuse(
        json: String,
        message: String,
        suggestion: String = REGENERATE,
        cause: Boolean = false
    ): AmplifyS3ConfigurationException = withClue(json) {
        val error = shouldThrow<AmplifyS3ConfigurationException> {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs(json)
        }
        error.message shouldBe message
        error.recoverySuggestion shouldBe suggestion
        (error.cause != null) shouldBe cause
        error
    }

    /** What an error renders by default: its texts, its string form and its stack trace with every cause. */
    private fun AmplifyS3ConfigurationException.renderings() =
        listOf(message.orEmpty(), recoverySuggestion, toString(), stackTraceToString())

    /** A Context whose raw resource [RESOURCE_ID] holds [bytes]. */
    private fun contextOpening(bytes: ByteArray) = contextWith(rawResources(ByteArrayInputStream(bytes)))

    private fun contextWith(raw: Resources): Context = mockk { every { resources } returns raw }

    private fun rawResources(stream: InputStream): Resources = mockk {
        every { openRawResource(RESOURCE_ID) } returns stream
    }

    private fun fixtureBytes(file: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("amplify-outputs/$file").shouldNotBeNull().use { it.readBytes() }

    /** Each fixture file named in expected.json, with the outcome it lists for it. */
    private fun sharedFixtures(): List<Pair<String, Outcome>> {
        val manifest = Json.parseToJsonElement(fixtureBytes("expected.json").decodeToString()).jsonObject
        return manifest.getValue("fixtures").jsonArray.map { element ->
            val fixture = element.jsonObject
            val configuration = fixture["configuration"]?.jsonObject
            val error = fixture["error"]?.jsonObject
            val outcome = if (configuration != null) {
                val buckets = configuration.getValue("buckets").jsonObject.mapValues { (_, info) ->
                    S3BucketInfo(info.jsonObject.text("bucketName"), info.jsonObject.text("region"))
                }
                Outcome.Loaded(
                    AmplifyS3ClientConfiguration(configuration.text("region"), configuration.text("bucket"), buckets)
                )
            } else {
                val refusal = error.shouldNotBeNull()
                Outcome.Refused(
                    refusal.text("message"),
                    refusal.text("suggestion"),
                    refusal.getValue("cause").jsonPrimitive.boolean
                )
            }
            fixture.text("file") to outcome
        }
    }

    private fun outcomeOf(load: () -> AmplifyS3ClientConfiguration): Outcome = try {
        Outcome.Loaded(load())
    } catch (error: AmplifyS3ConfigurationException) {
        Outcome.Refused(error.message, error.recoverySuggestion, error.cause != null)
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private sealed interface Outcome {
        data class Loaded(val configuration: AmplifyS3ClientConfiguration) : Outcome
        data class Refused(val message: String?, val suggestion: String, val hasCause: Boolean) : Outcome
    }

    /** The platform's error names the ID, and a non-file resource's value; the unit-test android.jar drops messages. */
    private class NotFound(override val message: String) : Resources.NotFoundException()

    private class ClosingAwareStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
            private set

        override fun close() {
            closed = true
        }
    }

    private class FailingStream(private val error: IOException) : InputStream() {
        var closed = false
            private set

        override fun read(): Int = throw error

        override fun read(b: ByteArray, off: Int, len: Int): Int = throw error

        override fun close() {
            closed = true
        }
    }
}

/** A Gen2 file at version 1.4, as Swift's tests write it, with [storage] (JSON text, or null for none) and [extra]. */
private fun gen2(storage: String?, vararg extra: Pair<String, String>) =
    jsonObject("version" to "\"1.4\"", "storage" to storage, *extra)

/** Swift's default storage section; each value is JSON text, and null leaves its key out. */
private fun storage(
    region: String? = "\"us-east-1\"",
    bucket: String? = "\"my-app-bucket\"",
    buckets: String? = null,
    plugins: String? = null
) = jsonObject("aws_region" to region, "bucket_name" to bucket, "buckets" to buckets, "plugins" to plugins)

/** Swift's photos entry of storage.buckets; each value is JSON text, and null leaves its key out. */
private fun photos(
    name: String? = "\"photos\"",
    bucketName: String? = "\"my-photos\"",
    region: String? = "\"eu-west-1\""
) = jsonObject("name" to name, "bucket_name" to bucketName, "aws_region" to region)

/** A JSON object of the members whose value, JSON text, isn't null. */
private fun jsonObject(vararg members: Pair<String, String?>) = members
    .filter { (_, value) -> value != null }
    .joinToString(", ", "{", "}") { (key, value) -> "\"$key\": $value" }
