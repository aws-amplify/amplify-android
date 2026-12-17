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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Instant

/** The configuration test clients use unless a test passes its own: one bucket, in us-east-1. */
internal val testConfiguration = AmplifyS3ClientConfiguration(region = "us-east-1", bucket = "my-app-bucket")

/** Static test credentials; no test sends a request to AWS. */
internal val testCredentials = AwsCredentialsProvider<AwsCredentials> { AwsCredentials.Static("AKIDEXAMPLE", "secret") }

/**
 * A client made through the internal constructor, whose requests all reach [engine], with a transfer runtime of its
 * own, a recording logger and the system's clocks unless a test passes its own. A `configureClient` that sets an engine
 * replaces [engine], and even its block form `httpClient { }` builds the SDK's default engine, which sends to AWS;
 * `httpClient(engine.managed()) { }` keeps a capturing engine. Building the SDK client reads `android.os.Build`, so its
 * tests run on Robolectric.
 */
internal fun testClient(
    configuration: AmplifyS3ClientConfiguration = testConfiguration,
    options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults(),
    engine: HttpClientEngine = CapturingHttpEngine(),
    runtime: TransferRuntime = isolatedRuntime(),
    logger: Logger = RecordingLogger(),
    credentials: AwsCredentialsProvider<AwsCredentials> = testCredentials,
    context: Context = ApplicationProvider.getApplicationContext(),
    clock: EngineClock = EngineClock.Default
): AmplifyS3Client = AmplifyS3Client(
    context,
    credentials,
    configuration,
    options,
    ClientDependencies(
        httpEngine = engine,
        runtime = runtime,
        clock = clock,
        logger = logger
    )
)

/**
 * A runtime of a test's own, whose stores keep their records in memory and whose file downloads' local files are the
 * JVM's; a client test builds no coordinator.
 */
internal fun isolatedRuntime() = TransferRuntime(
    EngineEnvironment(stores = { _, _ -> InMemoryTransferStore() }, downloadFiles = JvmDownloadFiles())
)

/** One HeadObject of `a.txt` in the test bucket, which a [CapturingHttpEngine] answers with an empty 200. */
internal suspend fun S3Client.headTestObject(): HeadObjectResponse = headObject {
    bucket = testConfiguration.bucket
    key = "a.txt"
}

/** The request's host. */
internal val HttpRequest.host: String
    get() = url.host.toString()

/** The request's `Authorization` header, or "" without one. */
internal val HttpRequest.authorization: String
    get() = headers["Authorization"].orEmpty()

/**
 * This error as it was thrown. With assertions on, as in tests, kotlinx.coroutines may rethrow a copy of an error that
 * crossed a coroutine boundary, with the original as the copy's cause; apps get the original.
 */
internal fun Throwable.asThrown(): Throwable = cause?.takeIf { it.javaClass == javaClass } ?: this

/** Null as a [T] whose type says it can't be null, as Java code can return it. */
@Suppress("UNCHECKED_CAST")
internal fun <T> javaNull(): T = null as T

/**
 * A wall clock that stays at [wall] until a test moves it, counting its reads; its monotonic clock moves with it from
 * 0, an origin as arbitrary as `System.nanoTime()`'s, so a monotonic reading taken for a date is far off.
 */
internal class TestClock(wall: Instant) : EngineClock {
    private val origin = wall

    @Volatile
    var wall: Instant = wall

    /** How many times [wallNow] has been read. */
    val wallReads = AtomicInteger()

    override fun now(): Long = (wall - origin).inWholeNanoseconds

    override fun wallNow(): Long {
        wallReads.incrementAndGet()
        return wall.toEpochMilliseconds()
    }
}

/**
 * A logger that keeps each message it is asked to log, with its level and the throwable passed with it, and then
 * throws what [throwing] makes, if anything, as an app's log sink that throws would.
 */
internal class RecordingLogger : Logger {
    private val lock = ReentrantLock()
    private val logged = mutableListOf<Triple<LogLevel, String, Throwable?>>()

    @Volatile
    var throwing: (() -> Throwable)? = null

    /** What was logged, oldest first. */
    val messages: List<Pair<LogLevel, String>>
        get() = lock.withLock { logged.map { (level, message) -> level to message } }

    /** The throwable passed with each message, oldest first; null where none was. */
    val causes: List<Throwable?>
        get() = lock.withLock { logged.map { it.third } }

    override fun log(level: LogLevel, cause: Throwable?, message: () -> String) = log(level, message(), cause)

    override fun log(level: LogLevel, message: String, cause: Throwable?) {
        lock.withLock { logged += Triple(level, message, cause) }
        throwing?.let { throw it() }
    }
}
