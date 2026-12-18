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
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.io.SdkManaged
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineDispatchers
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.Reattach
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.TestWorkManager
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testCredentials
import com.amplifyframework.storage.s3.client.support.testRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

private const val REGION = "Set AmplifyS3ClientConfiguration.region to the bucket's region, such as \"us-east-1\"."
private const val BUCKET = "Set AmplifyS3ClientConfiguration.bucket to the bucket's name."
private const val ENTRY_KEY = "Give each entry in AmplifyS3ClientConfiguration.buckets a name with no control " +
    "character."
private const val ENTRY_NAME = "Set its S3BucketInfo.bucketName to the bucket's name."
private const val ENTRY_REGION = "Set its S3BucketInfo.region to the bucket's region, such as \"us-east-1\"."
private const val EXPIRY = "Pass a duration of at least 1 second, such as 15 minutes (900 seconds)."
private const val THRESHOLD = "Pass a threshold from 0 to 5368709120 bytes, the largest single upload; larger " +
    "uploads use multipart upload."
private const val PART_SIZE = "Pass a part size from 5242880 to 5368709120 bytes; the default is 5 MiB."
private const val STALL = "Pass S3StallTimeout.Interval with a positive, finite duration (S3StallTimeout.seconds " +
    "from Java), or S3StallTimeout.Disabled to turn the stall timeout off."
private const val CHARSET = "a character other than a lowercase letter, a digit or a hyphen"
private const val NAME_CONTROL = "A bucket in buckets has a name that contains a control character."

// The shared vectors, by code point: NEL and ZWSP are whitespace in Swift's set and FS isn't, which is the opposite
// of what Char.isWhitespace() says for each; NEL and FS are also control characters, and so is TAB.
private val NEL = Char(0x0085)
private val ZWSP = Char(0x200B)
private val FS = Char(0x001C)
private val IDEOGRAPHIC_SPACE = Char(0x3000)
private val ESC = Char(0x001B)

/** The constructor's checks, in Swift's order with its texts, and what construction does and doesn't do. */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AmplifyS3ClientInitTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun `a valid configuration and options create a client that keeps them`() {
        // Given: a second bucket in a map the app keeps, an identity ID provider, and options off their defaults
        val buckets = mutableMapOf("photos" to S3BucketInfo("my-photos", "us-west-2"))
        val identity = IdentityIdProvider { "us-east-1:identity" }
        val options = AmplifyS3ClientOptions {
            identityIdProvider = identity
            defaultUrlExpiration = 60.seconds
            useAccelerateEndpoint = true
            multipartUploadThreshold = 0
            multipartUploadPartSize = ClientSettings.MAXIMUM_PART_SIZE
            progressStallTimeout = S3StallTimeout.Interval(30.seconds)
        }

        // When: the client is created, and the app then changes its map
        val client = testClient(AmplifyS3ClientConfiguration("eu-west-1", "my-app-bucket", buckets), options)
        buckets["videos"] = S3BucketInfo("my-videos", "us-west-2")

        // Then: the settings hold every value and the buckets as they were; s3Client is for the default region
        val settings = client.core.context.settings
        settings.configuration shouldBe AmplifyS3ClientConfiguration(
            "eu-west-1",
            "my-app-bucket",
            mapOf("photos" to S3BucketInfo("my-photos", "us-west-2"))
        )
        settings.defaultUrlExpiration shouldBe 60.seconds
        settings.useAccelerateEndpoint shouldBe true
        settings.multipartUploadThreshold shouldBe 0
        settings.multipartUploadPartSize shouldBe ClientSettings.MAXIMUM_PART_SIZE
        settings.progressStallTimeout shouldBe S3StallTimeout.Interval(30.seconds)
        client.core.context.identityIdProvider shouldBeSameInstanceAs identity
        client.s3Client.config.region shouldBe "eu-west-1"
        client.s3Client.config.enableAccelerate shouldBe false
        client.s3Client.config.disableS3ExpressSessionAuth shouldBe true
        client.s3Client.config.endpointUrl.shouldBeNull()
    }

    @Test
    fun `an invalid configuration is refused with a text naming what is wrong`() {
        // Given: each check's failures in check order, the shared whitespace vectors and control characters among them;
        // a TAB or a NEL in a region or a bucket name gets the whitespace text, and in a friendly name the control one
        val cases = listOf(
            Triple(region(""), "The region is empty or blank.", REGION),
            Triple(region(" $IDEOGRAPHIC_SPACE"), "The region is empty or blank.", REGION),
            Triple(region("us-east-1 "), "The region \"us-east-1 \" contains whitespace.", REGION),
            Triple(region("us-east-1$NEL"), "The region \"us-east-1$NEL\" contains whitespace.", REGION),
            Triple(region("us${ZWSP}east-1"), "The region \"us${ZWSP}east-1\" contains whitespace.", REGION),
            Triple(region("us-east-1\t"), "The region \"us-east-1\t\" contains whitespace.", REGION),
            Triple(region("us-east-1${Char(0x0001)}"), "The region contains a control character.", REGION),
            Triple(region("us-east-1$FS"), "The region contains a control character.", REGION),
            Triple(region("us-east-1${Char(0x007F)}"), "The region contains a control character.", REGION),
            Triple(region("us-east-1${Char(0x0080)}"), "The region contains a control character.", REGION),
            Triple(region("us-east-1${Char(0x009F)}"), "The region contains a control character.", REGION),
            Triple(
                region("s3.us-east-1.amazonaws.com"),
                "The region \"s3.us-east-1.amazonaws.com\" contains $CHARSET.",
                REGION
            ),
            Triple(region("US-EAST-1"), "The region \"US-EAST-1\" contains $CHARSET.", REGION),
            Triple(region("us_east_1"), "The region \"us_east_1\" contains $CHARSET.", REGION),
            Triple(
                region("eu-w${Char(0x00E9)}st-1"),
                "The region \"eu-w${Char(0x00E9)}st-1\" contains $CHARSET.",
                REGION
            ),
            Triple(bucket(""), "The bucket is empty or blank.", BUCKET),
            Triple(bucket(" $IDEOGRAPHIC_SPACE"), "The bucket is empty or blank.", BUCKET),
            Triple(bucket(" my-app-bucket"), "The bucket \" my-app-bucket\" contains whitespace.", BUCKET),
            Triple(bucket("my${ZWSP}bucket"), "The bucket \"my${ZWSP}bucket\" contains whitespace.", BUCKET),
            Triple(bucket("my-app-bucket\t"), "The bucket \"my-app-bucket\t\" contains whitespace.", BUCKET),
            Triple(bucket("my-app-bucket$NEL"), "The bucket \"my-app-bucket$NEL\" contains whitespace.", BUCKET),
            Triple(bucket("my${FS}bucket"), "The bucket contains a control character.", BUCKET),
            Triple(bucket("my-app-bucket${Char(0x0000)}"), "The bucket contains a control character.", BUCKET),
            Triple(bucket("my-app-bucket${Char(0x0080)}"), "The bucket contains a control character.", BUCKET),
            Triple(named("pho${Char(0x0001)}tos"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("pho\ttos"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("photos$ESC[2J"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("pho${FS}tos"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("pho${Char(0x007F)}tos"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("pho${NEL}tos"), NAME_CONTROL, ENTRY_KEY),
            Triple(named("pho${Char(0x009F)}tos"), NAME_CONTROL, ENTRY_KEY),
            Triple(photos("", "us-east-1"), "$PHOTOS has an empty or blank bucket name.", ENTRY_NAME),
            Triple(
                photos(" $IDEOGRAPHIC_SPACE", "us-east-1"),
                "$PHOTOS has an empty or blank bucket name.",
                ENTRY_NAME
            ),
            Triple(
                photos("my photos", "us-east-1"),
                "$PHOTOS has the bucket name \"my photos\", which contains whitespace.",
                ENTRY_NAME
            ),
            Triple(
                photos("my${ZWSP}photos", "us-east-1"),
                "$PHOTOS has the bucket name \"my${ZWSP}photos\", which contains whitespace.",
                ENTRY_NAME
            ),
            Triple(
                photos("my-photos\t", "us-east-1"),
                "$PHOTOS has the bucket name \"my-photos\t\", which contains whitespace.",
                ENTRY_NAME
            ),
            Triple(
                photos("my${NEL}photos", "us-east-1"),
                "$PHOTOS has the bucket name \"my${NEL}photos\", which contains whitespace.",
                ENTRY_NAME
            ),
            Triple(
                photos("my${FS}photos", "us-east-1"),
                "$PHOTOS has a bucket name that contains a control character.",
                ENTRY_NAME
            ),
            Triple(photos("my-photos", ""), "$PHOTOS has an empty or blank region.", ENTRY_REGION),
            Triple(photos("my-photos", " "), "$PHOTOS has an empty or blank region.", ENTRY_REGION),
            Triple(
                photos("my-photos", "eu-west-1\t"),
                "$PHOTOS has the region \"eu-west-1\t\", which contains whitespace.",
                ENTRY_REGION
            ),
            Triple(
                photos("my-photos", "eu-west-1$NEL"),
                "$PHOTOS has the region \"eu-west-1$NEL\", which contains whitespace.",
                ENTRY_REGION
            ),
            Triple(
                photos("my-photos", "eu-west-1${Char(0x0001)}"),
                "$PHOTOS has a region that contains a control character.",
                ENTRY_REGION
            ),
            Triple(
                photos("my-photos", "eu-west-1.example.com"),
                "$PHOTOS has the region \"eu-west-1.example.com\", which contains $CHARSET.",
                ENTRY_REGION
            )
        )

        // When / Then: each is refused with its text and suggestion
        cases.forEach { (configuration, message, suggestion) ->
            val error = shouldThrow<AmplifyS3ValidationException> { testClient(configuration) }
            withClue(configuration) {
                error.message shouldBe message
                error.recoverySuggestion shouldBe suggestion
            }
        }
    }

    @Test
    fun `invalid options are refused with a text naming the option and its value`() {
        // Given: each option's failures, at both ends of its range
        val cases = listOf(
            options { defaultUrlExpiration = Duration.ZERO } to expiry("0s"),
            options { defaultUrlExpiration = 999.milliseconds } to expiry("999ms"),
            options { defaultUrlExpiration = (-1).seconds } to expiry("-1s"),
            options { defaultUrlExpiration = Duration.INFINITE } to expiry("Infinity"),
            options { defaultUrlExpiration = -Duration.INFINITE } to expiry("-Infinity"),
            options { multipartUploadThreshold = -1 } to threshold(-1),
            options { multipartUploadThreshold = 5_368_709_121 } to threshold(5_368_709_121),
            options { multipartUploadPartSize = 0 } to partSize(0),
            options { multipartUploadPartSize = 5_242_879 } to partSize(5_242_879),
            options { multipartUploadPartSize = 5_368_709_121 } to partSize(5_368_709_121),
            options { progressStallTimeout = S3StallTimeout.Interval(Duration.ZERO) } to stall("0s"),
            options { progressStallTimeout = S3StallTimeout.Interval((-5).seconds) } to stall("-5s"),
            options { progressStallTimeout = S3StallTimeout.Interval(Duration.INFINITE) } to stall("Infinity"),
            options { progressStallTimeout = S3StallTimeout.seconds(-1) } to stall("-1s")
        )

        // When / Then
        cases.forEach { (options, expected) ->
            val error = shouldThrow<AmplifyS3ValidationException> { testClient(options = options) }
            withClue(options) {
                error.message shouldBe expected.first
                error.recoverySuggestion shouldBe expected.second
            }
        }
    }

    @Test
    fun `values at each range's ends, and bucket names the blank, whitespace and control checks pass, are accepted`() {
        // Given: each range's ends, a tiny stall timeout and none; legacy, dotted and ARN bucket names, which S3 may
        // accept, and a non-ASCII one, which it refuses: Android checks names for nothing more until Q14 is answered
        val options = listOf(
            options { defaultUrlExpiration = 1.seconds },
            options { defaultUrlExpiration = 7.days },
            options { defaultUrlExpiration = 365.days },
            options { multipartUploadThreshold = 0 },
            options { multipartUploadThreshold = ClientSettings.MAXIMUM_SINGLE_UPLOAD_SIZE },
            options { multipartUploadPartSize = ClientSettings.MINIMUM_PART_SIZE },
            options { multipartUploadPartSize = ClientSettings.MAXIMUM_PART_SIZE },
            options { progressStallTimeout = S3StallTimeout.Interval(1.milliseconds) },
            options { progressStallTimeout = S3StallTimeout.Disabled }
        )
        val configurations = listOf(
            region("cn-north-1"),
            region("us-gov-west-1"),
            bucket("My_Legacy_Bucket"),
            bucket("my.dotted.bucket"),
            bucket("arn:aws:s3:us-east-1:123456789012:accesspoint/photos"),
            bucket("m${Char(0x00FC)}ller-bucket"),
            AmplifyS3ClientConfiguration(
                "us-east-1",
                "my-app-bucket",
                mapOf(" Photos " to S3BucketInfo("My_Photos", "ap-southeast-2"))
            )
        )

        // When / Then: none is refused
        options.forEach { withClue(it) { testClient(options = it) } }
        configurations.forEach { withClue(it) { testClient(it) } }
        ClientSettings.MINIMUM_PART_SIZE shouldBe 5_242_880
        ClientSettings.MAXIMUM_PART_SIZE shouldBe 5_368_709_120
        ClientSettings.MAXIMUM_SINGLE_UPLOAD_SIZE shouldBe 5_368_709_120
    }

    @Test
    fun `the first invalid value is the one reported`() {
        // Given: configurations and options with two invalid values each, the earlier one in check order first, and an
        // invalid expiry beside every configuration, so the configuration is checked before the options; entries go
        // in code-unit order, as Swift sorts them, so an upper-case name comes first and case variants are both checked
        val configurations = listOf(
            AmplifyS3ClientConfiguration("", "") to "The region is empty or blank.",
            AmplifyS3ClientConfiguration("us-east-1", "", mapOf("photos" to S3BucketInfo("", ""))) to
                "The bucket is empty or blank.",
            buckets("zebra" to S3BucketInfo("", "us-east-1"), "apple" to S3BucketInfo("", "us-east-1")) to
                "The bucket \"apple\" in buckets has an empty or blank bucket name.",
            buckets("apple" to S3BucketInfo("", "us-east-1"), "Zebra" to S3BucketInfo("", "us-east-1")) to
                "The bucket \"Zebra\" in buckets has an empty or blank bucket name.",
            buckets("photos" to S3BucketInfo("", "us-east-1"), "Photos" to S3BucketInfo("my-photos", "us-east-1")) to
                "$PHOTOS has an empty or blank bucket name.",
            named("photos$ESC[2J", S3BucketInfo("", "")) to NAME_CONTROL,
            photos("", "") to "$PHOTOS has an empty or blank bucket name."
        )
        var configureClientRuns = 0
        val optionPairs = listOf(
            options {
                defaultUrlExpiration = Duration.ZERO
                multipartUploadThreshold = -1
            } to expiry("0s").first,
            options {
                multipartUploadThreshold = -1
                multipartUploadPartSize = 0
            } to threshold(-1).first,
            options {
                multipartUploadPartSize = 0
                progressStallTimeout = S3StallTimeout.Interval(Duration.ZERO)
            } to partSize(0).first,
            options {
                progressStallTimeout = S3StallTimeout.Interval(Duration.ZERO)
                configureClient { configureClientRuns++ }
            } to stall("0s").first
        )

        // When / Then: each reports its earlier value, and configureClient never ran
        configurations.forEach { (configuration, message) ->
            val error = shouldThrow<AmplifyS3ValidationException> {
                testClient(configuration, options { defaultUrlExpiration = Duration.ZERO })
            }
            withClue(configuration) { error.message shouldBe message }
        }
        optionPairs.forEach { (options, message) ->
            val error = shouldThrow<AmplifyS3ValidationException> { testClient(options = options) }
            withClue(options) { error.message shouldBe message }
        }
        configureClientRuns shouldBe 0
    }

    @Test
    fun `a refused client runs no configureClient and registers nothing, nor does one its guard refuses`() {
        // Given: a runtime of the test's own, and a configureClient that counts its runs
        val runtime = isolatedRuntime()
        val registry = runtime.registry
        var runs = 0
        val counting = options { configureClient { runs++ } }
        val moving = options { configureClient { region = "eu-west-1" } }

        // When: an empty region is refused, then a configureClient that moves the region
        shouldThrow<AmplifyS3ValidationException> { testClient(region(""), counting, runtime = runtime) }
        shouldThrow<AmplifyS3ValidationException> { testClient(options = moving, runtime = runtime) }

        // Then: validation ran before any SDK work, and neither client registered a context
        runs shouldBe 0
        registry.entryCount shouldBe 0
    }

    @Test
    fun `an SDK client that can't be built is a configuration error with a redacted cause, after the guards`() {
        // Given: a malformed aws.frameworkMetadata, which the SDK reads when it builds a client and refuses, and the
        // process's engine on dispatchers that hold what they are given
        val property = "aws.frameworkMetadata"
        val previous = System.getProperty(property)
        val held = HeldDispatcher()
        val runtime = TransferRuntime(
            EngineEnvironment.production(
                ApplicationProvider.getApplicationContext(),
                directory.newFolder("refused"),
                dispatchers = EngineDispatchers(held, held, held)
            )
        )
        val registry = runtime.registry
        System.setProperty(property, "not-a-name-and-version")
        try {
            // When: a client is built, and one whose configureClient moves the region
            val error = shouldThrow<AmplifyS3ConfigurationException> { testClient(runtime = runtime) }
            val guarded = shouldThrow<AmplifyS3ValidationException> {
                testClient(options = options { configureClient { region = "eu-west-1" } }, runtime = runtime)
            }

            // Then: a configuration error whose cause names only the SDK's error class; the guard came first
            error.message shouldBe "The S3 SDK client could not be built."
            error.recoverySuggestion shouldBe "Check what configureClient sets, and any AWS_ environment variables " +
                "or aws. system properties the app sets."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
            error.stackTraceToString() shouldNotContain "not-a-name-and-version"
            guarded.message shouldBe "configureClient changed the region from \"us-east-1\" to \"eu-west-1\"."
            registry.entryCount shouldBe 0
            // Neither launched a warm start, which comes only once a client is built
            held.tasks shouldBe 0
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    @Test
    fun `a configureClient that throws is a configuration error with a redacted cause`() {
        // Given: a configureClient that throws an error whose message names a secret
        val options = options { configureClient { throw IllegalArgumentException("token=abc123") } }

        // When
        val error = shouldThrow<AmplifyS3ConfigurationException> { testClient(options = options) }

        // Then
        error.message shouldBe "The S3 SDK client could not be built."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalArgumentException"
        error.stackTraceToString() shouldNotContain "abc123"
    }

    @Test
    fun `a default URL expiry above 7 days is logged once, as a warning`() {
        // Given: an expiry 1 second above S3's maximum, one 999 ms above it, which is signed in whole seconds, and
        // the default
        val loggers = List(4) { RecordingLogger() }

        // When: a client is created with each, and one with 8 days that its guard refuses
        testClient(options = options { defaultUrlExpiration = 604_801.seconds }, logger = loggers[0])
        testClient(options = options { defaultUrlExpiration = 7.days + 999.milliseconds }, logger = loggers[1])
        testClient(logger = loggers[2])
        shouldThrow<AmplifyS3ValidationException> {
            testClient(
                options = options {
                    defaultUrlExpiration = 8.days
                    configureClient { enableAccelerate = true }
                },
                logger = loggers[3]
            )
        }

        // Then: only the client created above 7 days warned, once
        loggers[0].messages shouldBe listOf(
            LogLevel.Warn to "defaultUrlExpiration is 604801 seconds, but S3 refuses a presigned URL that is valid " +
                "for more than 604800 seconds (7 days)."
        )
        loggers.drop(1).forEach { it.messages.shouldBeEmpty() }
    }

    @Test
    fun `creating a client touches only the application context, writes nothing and sends nothing`() {
        // Given: an empty base directory, the default one (null, the app's noBackupFilesDir, as outside tests), and a
        // capturing engine
        val base = directory.newFolder("base")
        val engine = CapturingHttpEngine()

        // When / Then: with each, through contexts that answer nothing but applicationContext, and a runtime whose
        // stores would go there, on dispatchers that hold what they are given, the client kept the application context
        // and called nothing else on either, so no WorkManager or file call; it left its warm start to run off its
        // thread, launched and not run (§5.4)
        listOf(base, null).forEach { baseDirectory ->
            val appContext = mockk<Context>()
            val context = mockk<Context> { every { applicationContext } returns appContext }
            val held = HeldDispatcher()
            val runtime = TransferRuntime(
                EngineEnvironment.production(
                    appContext,
                    baseDirectory,
                    dispatchers = EngineDispatchers(held, held, held)
                )
            )
            val client = testClient(context = context, runtime = runtime, engine = engine)
            withClue(baseDirectory) {
                client.core.appContext shouldBeSameInstanceAs appContext
                verify(exactly = 1) { context.applicationContext }
                confirmVerified(context, appContext)
                runtime.registry.all.shouldBeEmpty()
                held.tasks shouldBe 1
            }
        }

        // And: nothing was written to the base directory, and nothing was sent
        base.list().orEmpty().toList().shouldBeEmpty()
        engine.requests.shouldBeEmpty()
    }

    @Test
    fun `a client's construction then loads each configured bucket whose store exists, and opens nothing else`() =
        runTest(timeout = 30.seconds) {
            // Given: a base directory where an earlier launch left the default bucket's store and the photos bucket's,
            // a `buckets` entry, each holding a transfer, and none of the videos bucket's; WorkManager initialised;
            // and the process's engine over that directory, on this test's scheduler
            val files = File(directory.newFolder("base"), TransferStoreLocation.DIRECTORY_NAME)
            val default = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
            val photos = ScopeKey.of("my-photos", "eu-west-1")
            val videos = ScopeKey.of("my-videos", "eu-west-1")
            listOf(default to "saved", photos to "saved-photo").forEach { (scope, id) ->
                val earlier = sqliteStore(files, scope)
                earlier.upsert(testRecord(id))
                earlier.close()
            }
            val work = TestWorkManager()
            val lanes = StandardTestDispatcher(testScheduler)
            val runtime = TransferRuntime(
                EngineEnvironment.production(
                    ApplicationProvider.getApplicationContext(),
                    files.parentFile,
                    dispatchers = EngineDispatchers(lanes, lanes, lanes)
                )
            )
            try {
                // When: a client of the three buckets is built, then what it launched runs, short of the startup
                // cleanup's re-run, which production's engine arms 24 h on
                val buckets = mapOf(
                    "photos" to S3BucketInfo("my-photos", "eu-west-1"),
                    "videos" to S3BucketInfo("my-videos", "eu-west-1")
                )
                // Kept, as the runtime holds the client and its context only weakly (D36).
                val client = testClient(testConfiguration.copy(buckets = buckets), runtime = runtime)
                val builtByTheConstructor = runtime.registry.all
                runCurrent()

                // Then: the constructor built nothing; its warm start built the default bucket's coordinator and the
                // photos bucket's, each of which loaded its store and ran its startup cleanup with the client's
                // context, the next run armed, and opened or made nothing of the videos bucket's
                builtByTheConstructor.shouldBeEmpty()
                runtime.registry.all.map { it.scope } shouldBe listOf(default, photos)
                runtime.registry.coordinator(default).snapshot().reattach shouldBe
                    Reattach.Done(epoch = 1, loaded = listOf(TransferId("saved")))
                runtime.registry.coordinator(photos).snapshot().reattach shouldBe
                    Reattach.Done(epoch = 1, loaded = listOf(TransferId("saved-photo")))
                listOf(default, photos).forEach { scope ->
                    runtime.registry.coordinator(scope).snapshot().cleanup.run {
                        phase shouldBe "Done"
                        nextRunAt.shouldNotBeNull()
                    }
                }
                files.list().orEmpty().filter { videos.hash16.value in it }.shouldBeEmpty()
                client.close()
            } finally {
                runtime.shutdownForTests()
                work.close()
            }
        }

    @Test
    fun `before the device's first unlock a client's construction looks for no store and loads nothing`() =
        runTest(timeout = 30.seconds) {
            // Given: the default bucket's store an earlier launch left, a user not yet unlocked, and the process's
            // engine over that directory, on this test's scheduler, with WorkManager's getInstance watched
            val files = File(directory.newFolder("base"), TransferStoreLocation.DIRECTORY_NAME)
            val earlier = sqliteStore(files, ScopeKey.of(testConfiguration.bucket, testConfiguration.region))
            earlier.upsert(testRecord("saved"))
            earlier.close()
            val before = files.list().orEmpty().toSet()
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            shadowOf(appContext.getSystemService(UserManager::class.java)).setUserUnlocked(false)
            val lanes = StandardTestDispatcher(testScheduler)
            val logger = RecordingLogger()
            val runtime = TransferRuntime(
                EngineEnvironment.production(
                    appContext,
                    files.parentFile,
                    logger = logger,
                    dispatchers = EngineDispatchers(lanes, lanes, lanes)
                )
            )
            try {
                mockkObject(WorkManager.Companion) {
                    // When: a client is built, then what it launched runs
                    testClient(runtime = runtime)
                    advanceUntilIdle()

                    // Then: its warm start asked for nothing, WorkManager included, and built no coordinator, and
                    // the directory is as it was
                    val skipped = "A client's warm start asks for nothing before the device's first unlock; its " +
                        "buckets' stores load at their first need after the unlock."
                    logger.messages shouldContain (LogLevel.Debug to skipped)
                    verify(exactly = 0) { WorkManager.getInstance(any<Context>()) }
                    runtime.registry.all.shouldBeEmpty()
                    files.list().orEmpty().toSet() shouldBe before
                }
            } finally {
                runtime.shutdownForTests()
            }
        }

    @Test
    fun `a context with no application context is the one the client keeps`() {
        // Given: a context whose applicationContext is null, as a ContextImpl's is during Application.attachBaseContext
        val context = mockk<Context> { every { applicationContext } returns null }

        // When
        val client = testClient(context = context)

        // Then
        client.core.appContext shouldBeSameInstanceAs context
    }

    @Test
    fun `the buckets the client keeps and registers are the ones it checked, though the app's map changes`() {
        // Given: an app map that gains an invalid entry as soon as it is first read, as when another thread adds one
        // while the client is created
        val photos = "photos" to S3BucketInfo("my-photos", "eu-west-1")
        val videos = "videos" to S3BucketInfo("my videos", "us-west-2")
        val buckets = ChangedOnFirstRead(first = mapOf(photos), later = mapOf(photos, videos))
        val runtime = isolatedRuntime()
        val registry = runtime.registry

        // When
        val client = testClient(testConfiguration.copy(buckets = buckets), runtime = runtime)

        // Then: it keeps and registers the default bucket and photos only
        client.core.context.settings.configuration.buckets shouldBe mapOf(photos)
        registry.scopeCount shouldBe 2
        registry.contexts(ScopeKey.of("my videos", "us-west-2")).shouldBeEmpty()
    }

    @Test
    fun `a root copy that can't be built is a configuration error that closes s3Client and registers nothing`() {
        // Given: a configureClient credentials provider that the SDK shares once per client it builds, and that
        // refuses a second share, with a message naming a secret: s3Client builds, and its root copy doesn't
        val provider = SharedOnceCredentials()
        val runtime = isolatedRuntime()
        val registry = runtime.registry
        val options = options { configureClient { credentialsProvider = provider } }

        // When
        val error = shouldThrow<AmplifyS3ConfigurationException> { testClient(options = options, runtime = runtime) }

        // Then: a configuration error whose cause names only the error's class; s3Client was closed, which released
        // its share, and nothing was registered
        error.message shouldBe "The S3 SDK client could not be built."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
        error.stackTraceToString() shouldNotContain "abc123"
        provider.shares shouldBe 2
        provider.unshares shouldBe 1
        registry.entryCount shouldBe 0
    }

    @Test
    fun `a client registers its context once for each configured scope`() {
        // Given: buckets that list the default bucket too, and two names for one other bucket
        val runtime = isolatedRuntime()
        val registry = runtime.registry
        val configuration = AmplifyS3ClientConfiguration(
            "us-east-1",
            "my-app-bucket",
            mapOf(
                "default" to S3BucketInfo("my-app-bucket", "us-east-1"),
                "photos" to S3BucketInfo("my-photos", "eu-west-1"),
                "albums" to S3BucketInfo("my-photos", "eu-west-1")
            )
        )

        // When
        val context = testClient(configuration, runtime = runtime).core.context

        // Then: two scopes, each with the context once, and no other scope; registering built no coordinator (§5.4)
        val default = ScopeKey.of("my-app-bucket", "us-east-1")
        val photos = ScopeKey.of("my-photos", "eu-west-1")
        context.settings.configuredScopes shouldBe setOf(default, photos)
        registry.entryCount shouldBe 2
        registry.contexts(default) shouldBe listOf(context)
        registry.contexts(photos) shouldBe listOf(context)
        registry.contexts(ScopeKey.of("my-photos", "us-east-1")).shouldBeEmpty()
        registry.all.shouldBeEmpty()
    }

    @Test
    fun `the public constructor registers the client in the process's registry`() {
        // Given: a bucket no other test uses
        val configuration = AmplifyS3ClientConfiguration("us-east-1", "my-public-constructor-bucket")

        // When: the client is created as an app creates it, which sends nothing
        val client = AmplifyS3Client(ApplicationProvider.getApplicationContext(), testCredentials, configuration)

        // Then
        TransferRuntime.get(ApplicationProvider.getApplicationContext())
            .registry.contexts(ScopeKey.of("my-public-constructor-bucket", "us-east-1")) shouldContain
            client.core.context
        client.s3Client.config.region shouldBe "us-east-1"
    }

    private companion object {
        const val PHOTOS = "The bucket \"photos\" in buckets"

        fun region(region: String) = testConfiguration.copy(region = region)

        fun bucket(bucket: String) = testConfiguration.copy(bucket = bucket)

        fun photos(bucketName: String, region: String) =
            testConfiguration.copy(buckets = mapOf("photos" to S3BucketInfo(bucketName, region)))

        fun named(name: String, info: S3BucketInfo = S3BucketInfo("my-photos", "us-east-1")) =
            testConfiguration.copy(buckets = mapOf(name to info))

        fun buckets(vararg entries: Pair<String, S3BucketInfo>) = testConfiguration.copy(buckets = mapOf(*entries))

        fun options(block: AmplifyS3ClientOptions.Builder.() -> Unit) = AmplifyS3ClientOptions(block)

        fun expiry(value: String) = "defaultUrlExpiration is $value; it must be finite and at least 1 second." to EXPIRY

        fun threshold(value: Long) =
            "multipartUploadThreshold is $value bytes; it must be from 0 to 5 GiB." to THRESHOLD

        fun partSize(value: Long) =
            "multipartUploadPartSize is $value bytes; it must be from 5 MiB to 5 GiB." to PART_SIZE

        fun stall(value: String) = "progressStallTimeout is $value; it must be finite and greater than 0." to STALL
    }
}

// An app's map that another thread changes to [later] just after its entries are first read.
private class ChangedOnFirstRead<K, V>(first: Map<K, V>, private val later: Map<K, V>) : AbstractMap<K, V>() {
    private var current = first

    override val size: Int
        get() = current.size

    override val entries: Set<Map.Entry<K, V>>
        get() = current.entries.also { current = later }
}

// Credentials the SDK manages: each SDK client built with them shares them, and they refuse a second share.
@OptIn(InternalApi::class)
private class SharedOnceCredentials : CredentialsProvider, SdkManaged {
    var shares = 0
    var unshares = 0

    override suspend fun resolve(attributes: Attributes) = Credentials("AKIDEXAMPLE", "secret")

    override fun share() {
        if (++shares > 1) throw IllegalStateException("token=abc123 is shared already")
    }

    override fun unshare(): Boolean {
        unshares++
        return true
    }
}

// A dispatcher that keeps what it is given and runs none of it, so a test sees what a constructor left to run.
private class HeldDispatcher : CoroutineDispatcher() {
    private val held = AtomicInteger()

    /** How many tasks it was given. */
    val tasks: Int
        get() = held.get()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        held.incrementAndGet()
    }
}
