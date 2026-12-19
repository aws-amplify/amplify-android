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

import android.system.ErrnoException
import android.system.StructStat
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import aws.sdk.kotlin.runtime.ConfigurationException
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.identity.IdentityProviderException
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.net.url.Url
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Bucket
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3CopyOptions
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3GetUrlOptions
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3ListOptions
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3SubpathStrategy
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3UploadDataOptions
import com.amplifyframework.storage.s3.client.S3UploadFileOptions
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.machines.DownloadErrors
import com.amplifyframework.storage.s3.client.internal.machines.ForeignCancellation
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUpload
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUploadMachine
import com.amplifyframework.storage.s3.client.internal.machines.PartSource
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.machines.UploadMachine
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.StoredKind
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.transport.AndroidDownloadFiles
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFileErrors
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.TransportErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadDataErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.copyBody
import com.amplifyframework.storage.s3.client.internal.transport.stageData
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.DeviceFailures
import com.amplifyframework.storage.s3.client.support.DownloadSubmitted
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.FileDownloadSubmitted
import com.amplifyframework.storage.s3.client.support.JvmDownloadFiles
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.JvmStagingFiles
import com.amplifyframework.storage.s3.client.support.MultipartFixture
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.TestDriver
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.answer
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.finishedError
import com.amplifyframework.storage.s3.client.support.give
import com.amplifyframework.storage.s3.client.support.javaNull
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3DeleteResult
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesCut
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.submitDownload
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testCredentials
import com.amplifyframework.storage.s3.client.support.testGet
import com.amplifyframework.storage.s3.client.support.testRecord
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The privacy suite (D25): for every error source in [sources], SDK calls, path resolution, bucket resolution,
 * getUrl, the transfer store, the coordinator, its retry policy and its hold, and a closed client, no key, identity
 * ID, presigned-URL parameter, local path or foreign message reaches an error's message, recovery suggestion,
 * `toString()` or stack trace, except that the app's own provider's throwable stays the cause, so the stack trace, and
 * only the stack trace, prints its message as the provider wrote it (D25 (2)). A PR that adds an error source adds its
 * rows to [sources].
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class ErrorPrivacyTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val identityId = "us-east-1:abcd"
    private val key = "private/$identityId/photo.jpg"
    private val esc = Char(0x1B)
    private val localPath = "/data/user/0/com.example/files"
    private val accessPointHost = "my-ap-123456789012.s3-accesspoint.us-east-1.amazonaws.com"
    private val presignedUrl =
        "https://my-app-bucket.s3.us-east-1.amazonaws.com/$key?X-Amz-Algorithm=AWS4-HMAC-SHA256" +
            "&X-Amz-Credential=AKIDEXAMPLE%2F20261215%2Fus-east-1%2Fs3%2Faws4_request&X-Amz-Signature=0123456789abcdef"

    // S3's same-account AccessDenied message, which names the principal and the object's ARN.
    private val accessDeniedMessage = "User: arn:aws:sts::123456789012:assumed-role/authRole/CognitoIdentity" +
        "Credentials is not authorized to perform: s3:GetObject on resource: \"arn:aws:s3:::my-app-bucket/$key\" " +
        "because no identity-based policy allows the s3:GetObject action"

    // What no rendering of any error may hold, besides each source's own foreign text.
    private val secrets = listOf(key, identityId, "X-Amz-", localPath, "arn:aws", "123456789012")

    /** What an error's cause must be: none, for the client's own errors; a [RedactedCause]; or the raw throwable. */
    private enum class Cause { NONE, REDACTED, RAW }

    /**
     * One error source: how its error comes about, the foreign text the error underneath holds, whether that holds a
     * whole secret too, and what its [cause] must be. The client's own errors have nothing underneath ([Cause.NONE]):
     * [foreign] is then null, and [given] is what the client was given as it resolved, such as the key.
     */
    private class Source(
        val name: String,
        val foreign: String?,
        val holdsSecret: Boolean = true,
        val cause: Cause = Cause.REDACTED,
        val given: () -> List<String> = { emptyList() },
        val error: suspend () -> AmplifyS3Exception
    )

    // A failure of one real SDK call for the private key, through perform, the engine answering with [answer], or
    // closed before the call.
    private suspend fun failure(
        call: S3Call = S3Call.GET,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults(),
        credentials: AwsCredentialsProvider<AwsCredentials> = testCredentials,
        bucket: String = "my-app-bucket",
        closeEngine: Boolean = false,
        answer: suspend (HttpRequest) -> HttpResponse
    ): AmplifyS3Exception {
        val engine = CapturingHttpEngine(answer)
        val client = testClient(engine = engine, options = options, credentials = credentials)
        val own = client.core.context.clients.client("us-east-1", accelerate = false)
        if (closeEngine) engine.close()
        return shouldThrow<AmplifyS3Exception> {
            client.core.perform(S3Action.GET_PROPERTIES) { call.send(own, key, bucket) }
        }
    }

    // Options whose configureClient sets a credentials provider that throws [failure], which no recorder sees.
    private fun replacedProvider(failure: Exception) = AmplifyS3ClientOptions {
        configureClient {
            credentialsProvider = object : CredentialsProvider {
                override suspend fun resolve(attributes: Attributes): Credentials = throw failure
            }
        }
    }

    // A failure to resolve [path] for an operation of a client whose identity ID provider is [provider].
    private suspend fun resolution(
        path: S3Path,
        provider: IdentityIdProvider? = IdentityIdProvider { identityId }
    ): AmplifyS3Exception {
        val client = testClient(options = AmplifyS3ClientOptions { identityIdProvider = provider })
        return shouldThrow<AmplifyS3Exception> { client.core.context.pathResolver().key(path) }
    }

    // An invalid string path, which the error must not show.
    private fun stringPath(name: String, path: String) =
        Source(name, null, cause = Cause.NONE, given = { listOf(path) }) { resolution(S3Path.fromString(path)) }

    // An identity path whose function returns what [build] makes of the identity ID, null included, as Java code can;
    // the error must show neither the identity ID the function was given nor the key it built.
    private fun identityPath(name: String, build: (identityId: String) -> String?): Source {
        val seen = mutableListOf<String>()
        val function = { identityId: String -> build(identityId).also { seen += listOfNotNull(identityId, it) } }

        @Suppress("UNCHECKED_CAST")
        val path = S3Path.fromIdentityId(function as (identityId: String) -> String)
        return Source(name, null, cause = Cause.NONE, given = { seen.filter { it.isNotEmpty() } }) { resolution(path) }
    }

    // A refused bucket reference, resolved by a client whose one buckets entry has an upper-case name. Its text may
    // name a bucket, a region or a buckets name (D25 (1)); [hidden] is what it must leave out.
    private fun bucketReference(
        name: String,
        bucket: S3Bucket,
        accelerate: Boolean = false,
        hidden: List<String> = emptyList()
    ) = Source(name, null, holdsSecret = false, cause = Cause.NONE, given = { hidden }) {
        val legacy = "legacy" to S3BucketInfo("MyLegacyBucket", "us-east-1")
        val client = testClient(configuration = testConfiguration.copy(buckets = mapOf(legacy)))
        shouldThrow<AmplifyS3Exception> { client.core.context.buckets.scope(bucket, accelerate) }
    }

    private fun bucketInfo(bucketName: String, region: String = "eu-west-1") =
        S3Bucket.fromBucketInfo(S3BucketInfo(bucketName, region))

    // getUrl's failure for the private key, with [options], on a client with [clientOptions] and [credentials], whose
    // engine answers its HEAD with [answer].
    private suspend fun urlFailure(
        options: S3GetUrlOptions = S3GetUrlOptions.defaults(),
        clientOptions: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults(),
        credentials: AwsCredentialsProvider<AwsCredentials> = testCredentials,
        answer: suspend (HttpRequest) -> HttpResponse = { s3Response(200) }
    ): AmplifyS3Exception {
        val engine = CapturingHttpEngine(answer)
        val client = testClient(engine = engine, options = clientOptions, credentials = credentials)
        return client.getUrl(S3Path.fromString(key), options).shouldBeFailure().error
    }

    // A key under the private prefix that a list response names.
    private val listedKey = "private/$identityId/listed.jpg"

    // A ListObjectsV2 body whose ListBucketResult holds [elements].
    private fun listBody(elements: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ListBucketResult>$elements</ListBucketResult>"

    // list's failure for [path], the private prefix unless a source passes its own, with [options], on a client with
    // an identity ID provider whose engine answers with [answer].
    private suspend fun listFailure(
        options: S3ListOptions = S3ListOptions.defaults(),
        path: S3Path = S3Path.fromString("private/$identityId/"),
        answer: suspend (HttpRequest) -> HttpResponse = { s3Response(200, listBody("")) }
    ): AmplifyS3Exception {
        val client = testClient(
            engine = CapturingHttpEngine(answer),
            options = AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { identityId } }
        )
        return client.list(path, options).shouldBeFailure().error
    }

    // listAll's failure for the private prefix, on a client with an identity ID provider and no SDK retries, whose
    // engine answers its requests in turn with [answers].
    private suspend fun listAllFailure(vararg answers: HttpResponse): AmplifyS3Exception {
        val calls = AtomicInteger()
        val client = testClient(
            engine = CapturingHttpEngine { answers[calls.getAndIncrement()] },
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider { identityId }
                configureClient { retryStrategy { maxAttempts = 1 } }
            }
        )
        return client.listAll(S3Path.fromString("private/$identityId/")).shouldBeFailure().error
    }

    // A list page marked truncated, whose token is [token].
    private fun truncatedPage(token: String) = s3Response(
        200,
        listBody("<IsTruncated>true</IsTruncated><NextContinuationToken>$token</NextContinuationToken>")
    )

    // remove's failure for the private key, built from the identity ID, whose engine answers with [answer].
    private suspend fun removeFailure(answer: suspend (HttpRequest) -> HttpResponse): AmplifyS3Exception {
        val client = testClient(
            engine = CapturingHttpEngine(answer),
            options = AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { identityId } }
        )
        return client.remove(S3Path.fromIdentityId { "private/$it/photo.jpg" }).shouldBeFailure().error
    }

    // removeMany's failure for [path], the private key built from the identity ID unless a source passes its own, on a
    // client whose SDK calls never retry and whose engine answers its one batch with [answer].
    private suspend fun removeManyFailure(
        path: S3Path = S3Path.fromIdentityId { "private/$it/photo.jpg" },
        answer: suspend (HttpRequest) -> HttpResponse = { s3DeleteResult("") }
    ): AmplifyS3Exception {
        val client = testClient(
            engine = CapturingHttpEngine(answer),
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider { identityId }
                configureClient { retryStrategy { maxAttempts = 1 } }
            }
        )
        return client.removeMany(listOf(path)).shouldBeFailure().error
    }

    // A key with U+0001, which removeMany refuses; its text names the code point, never the key.
    private val notXmlKey = "private/$identityId/photo\u0001.jpg"

    // copy's failure from the private key, built from the identity ID, to [destination], with [options], on a client
    // whose SDK calls never retry and whose engine answers with [answer].
    private suspend fun copyFailure(
        options: S3CopyOptions = S3CopyOptions.defaults(),
        destination: S3Path = S3Path.fromIdentityId { "private/$it/copy.jpg" },
        answer: suspend (HttpRequest) -> HttpResponse = { s3Response(200) }
    ): AmplifyS3Exception {
        val client = testClient(
            engine = CapturingHttpEngine(answer),
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider { identityId }
                configureClient { retryStrategy { maxAttempts = 1 } }
            }
        )
        return client.copy(S3Path.fromIdentityId { "private/$it/photo.jpg" }, destination, options)
            .shouldBeFailure().error
    }

    // An access point ARN as copy's source bucket, which names the account.
    private val accessPointArn = "arn:aws:s3:us-east-1:123456789012:accesspoint/my-ap"

    // What [fail] makes a transfer store throw: a store whose directory, of its own, names the identity ID, as an app's
    // path may name a user. The directory goes afterwards.
    private suspend fun storeFailure(
        driver: SQLiteDriver = TestDriver(),
        userUnlocked: Boolean = true,
        fail: suspend (SQLiteTransferStore, TransferStoreLocation) -> Unit
    ): AmplifyS3Exception {
        val base = Files.createTempDirectory("transfer-store").toFile()
        val directory = File(base, identityId)
        val scope = ScopeKey.of("my-app-bucket", "us-east-1")
        val store = SQLiteTransferStore(
            scope,
            directory = { directory },
            lane = Dispatchers.IO.limitedParallelism(1),
            logger = RecordingLogger(),
            userUnlocked = { userUnlocked },
            driver = driver
        )
        try {
            return shouldThrow<AmplifyS3TransferException> {
                fail(store, TransferStoreLocation(directory, scope.hash16))
            }
        } finally {
            store.close()
            base.deleteRecursively()
        }
    }

    // A transfer store's own failure, with nothing underneath: it must show no part of the store's directory.
    private fun storeOwnFailure(
        name: String,
        userUnlocked: Boolean = true,
        fail: suspend (SQLiteTransferStore, TransferStoreLocation) -> Unit
    ): Source {
        val seen = mutableListOf<String>()
        return Source(name, null, cause = Cause.NONE, given = { seen }) {
            storeFailure(userUnlocked = userUnlocked) { store, location ->
                seen += location.directory.path
                fail(store, location)
            }
        }
    }

    // What a transfer the coordinator fails ends with: [submit] submits it on an engine of its own, on a scheduler this
    // drives, after the coordinator stops when [stopped]. The engine stops afterwards, and its end is checked.
    private suspend fun transferFailure(
        stopped: Boolean = false,
        submit: (EngineHarness) -> Submitted
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler)
        val stop = { CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() } }
        if (stopped) {
            engine.coordinator
            stop()
            scheduler.advanceUntilIdle()
        }
        val submitted = submit(engine)
        scheduler.advanceUntilIdle()
        val error = submitted.operation.result().shouldBeFailure().error
        stop()
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // What a download's effect fails with when its sink throws an I/O error naming the partial file: an attempt that
    // cuts the sink first, or a checkpoint that forces it.
    private suspend fun sinkFailure(checkpoint: Boolean): AmplifyS3Exception {
        val readOnly = IOException("$localPath/.photo.jpg.part: Read-only file system")
        val sink = object : DownloadSink {
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

            override fun truncate(size: Long): Unit = throw readOnly

            override fun force(): Unit = throw readOnly
        }
        val tag = AttemptTag(TransferId.random(), 0, 1)
        return when (checkpoint) {
            true -> perform(EffectRequest.Checkpoint(tag, sink, 40)).shouldBeInstanceOf<EffectOutcome.Failed>().error
            false -> {
                val attempt = EffectRequest.Attempt(
                    tag,
                    testGet(key, sink, from = 40),
                    FakeTransport(),
                    ProgressCounter(tag, null) {}
                )
                perform(attempt).shouldBeInstanceOf<EffectOutcome.Attempted>().outcome
                    .shouldBeInstanceOf<AttemptOutcome.Failed>().error.shouldBeInstanceOf<AmplifyS3Exception>()
            }
        }
    }

    // A list of a prefix that [build] makes from the identity ID; the error must show neither the ID nor the prefix.
    private fun identityPrefix(name: String, build: (identityId: String) -> String): Source {
        val seen = mutableListOf<String>()
        val path = S3Path.fromIdentityId { identityId -> build(identityId).also { seen += listOf(identityId, it) } }
        return Source(name, null, cause = Cause.NONE, given = { seen }) { listFailure(path = path) }
    }

    // An upload ID, which S3's NoSuchUpload body names.
    private val uploadId = "VXBsb2FkIElEIGZvciBlbHZpbmcncyBteS1tb3ZpZS5tMnRzIHVwbG9hZA"

    // A customer managed key's ARN, naming its account, with a curly quote pasted into it.
    private val kmsKeyId = "arn:aws:kms:us-east-1:123456789012:key/my\u2019key"

    // A content type that names the identity ID, with a character a header can't carry.
    private val contentType = "image/$identityId-é"

    // A directory an app might pass as an upload's source, whose path names the identity ID.
    private val sourceDirectory: File by lazy { Files.createTempDirectory(identityId).toFile() }

    // What [inspect] refuses [file] with.
    private fun FileInspector.refusalOf(file: File): AmplifyS3Exception =
        shouldThrow<AmplifyS3Exception> { inspect(file) }

    // A download's sink on a full device, whose writes fail naming the partial file.
    private fun fullDevice() = object : DownloadSink {
        override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int): Unit =
            throw IOException("$localPath/.photo.jpg.part: No space left on device")

        override fun truncate(size: Long) = Unit

        override fun force() = Unit
    }

    // A download attempt's counter, which posts nowhere.
    private fun counter() = ProgressCounter(AttemptTag(TransferId.random(), 0, 1), null) {}

    private val sources = listOf(
        Source("S3's AccessDenied, whose message names the object's ARN", "not authorized") {
            failure { s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage)) }
        },
        Source("NoSuchKey, whose body names the key", "The specified key does not exist") {
            failure {
                s3Response(404, s3ErrorXml("NoSuchKey", "The specified key does not exist.", extra = "<Key>$key</Key>"))
            }
        },
        Source("a region mismatch, whose message quotes the key", "is wrong") {
            failure {
                s3Response(
                    400,
                    s3ErrorXml("AuthorizationHeaderMalformed", "the region 'eu-west-1' is wrong for $key", "us-west-2")
                )
            }
        },
        Source("an endpoint rule, whose message names the bucket's ARN", "Invalid ARN") {
            failure(bucket = "arn:aws:s3:us-east-1:123456789012:private/$identityId") { s3Response(200) }
        },
        Source("an engine's I/O error that quotes a presigned URL", "unexpected end of stream") {
            failure { throw HttpException(IOException("unexpected end of stream on $presignedUrl"), retryable = true) }
        },
        Source("a host lookup failure that quotes the URL", "Unable to resolve") {
            failure { throw HttpException(UnknownHostException("Unable to resolve $presignedUrl"), retryable = true) }
        },
        Source("an upload file that vanished, named by its path", "No such file") {
            failure(S3Call.PUT) { throw HttpException(FileNotFoundException("$localPath/$key (No such file)")) }
        },
        Source("an upload file that vanished, as java.nio names it", "is gone") {
            failure(S3Call.PUT) { throw HttpException(NoSuchFileException("$localPath/$key", null, "is gone")) }
        },
        Source("an untrusted certificate, which names an access point's host and the key", "No name matching") {
            failure {
                val certificate = CertificateException("No name matching $accessPointHost found, for $key")
                throw HttpException(
                    SSLHandshakeException("PKIX path building failed").apply { initCause(certificate) },
                    HttpErrorCode.TLS_NEGOTIATION_ERROR,
                    true
                )
            }
        },
        Source("an attempt timeout set in configureClient", "exceeded configured timeout", holdsSecret = false) {
            failure(options = AmplifyS3ClientOptions { configureClient { attemptTimeout = 1.seconds } }) {
                awaitCancellation()
            }
        },
        Source("an HTTP engine that was closed", "already closed", holdsSecret = false) {
            failure(closeEngine = true) { s3Response(200) }
        },
        Source("an error body that isn't XML, which quotes the key", "Not Found:") {
            failure { s3Response(404, "Not Found: $key") }
        },
        // The SDK's parser quotes a few characters around where it failed, here a fragment of the key.
        Source("a success body the SDK can't read, which starts the key", "<<pri", holdsSecret = false) {
            failure(S3Call.LIST) { s3Response(200, "<<$key") }
        },
        // getProperties: the HeadObject deserializer's parse errors quote or name the header's value.
        Source(
            "a HEAD's Last-Modified the SDK can't parse, which its error quotes",
            "2026-12-15T10:00:00Z",
            holdsSecret = false
        ) {
            failure(S3Call.HEAD) { s3Response(200, headers = mapOf("Last-Modified" to "2026-12-15T10:00:00Z")) }
        },
        Source(
            "a HEAD's Last-Modified on a day that doesn't exist, which java.time names",
            "FEBRUARY 31",
            holdsSecret = false
        ) {
            failure(S3Call.HEAD) {
                s3Response(200, headers = mapOf("Last-Modified" to "Wed, 31 Feb 2015 07:28:00 GMT"))
            }
        },
        Source("a HEAD's Content-Length the SDK can't parse, which its error quotes", "12 bytes", holdsSecret = false) {
            failure(S3Call.HEAD) { s3Response(200, headers = mapOf("Content-Length" to "12 bytes")) }
        },
        Source(
            "the app's credentials provider failing during a request",
            "The session expired.",
            holdsSecret = false,
            cause = Cause.RAW
        ) {
            failure(credentials = AwsCredentialsProvider { throw IllegalStateException("The session expired.") }) {
                s3Response(200)
            }
        },
        Source("a configureClient provider's CredentialsProviderException, naming the identity", "in the profile") {
            failure(options = replacedProvider(CredentialsProviderException("No $identityId in the profile."))) {
                s3Response(200)
            }
        },
        Source("a configureClient provider's IdentityProviderException, naming the identity", "No identity for") {
            failure(options = replacedProvider(IdentityProviderException("No identity for $identityId."))) {
                s3Response(200)
            }
        },
        Source("a configureClient provider's ConfigurationException, naming a path", "No profile in") {
            failure(options = replacedProvider(ConfigurationException("No profile in $localPath/config."))) {
                s3Response(200)
            }
        },
        Source("a configureClient provider's other failure, naming a path", "Can't read") {
            failure(options = replacedProvider(IllegalStateException("Can't read $localPath/credentials"))) {
                s3Response(200)
            }
        },
        // Path resolution: the client's own errors, and the app's identity ID provider's and path function's failures.
        stringPath("a key with a \"..\" segment", "private/$identityId/../photo.jpg"),
        identityPath("an identity path whose key has a \".\" segment") { "private/$it/./photo.jpg" },
        stringPath("a key over 1,024 bytes", key + "a".repeat(1_024)),
        identityPath("an identity path whose key is over 1,024 bytes") { "private/$it/photo.jpg" + "a".repeat(1_024) },
        stringPath("a key that starts with \"/\"", "/$key"),
        identityPath("an identity path whose key starts with \"/\"") { "/private/$it/photo.jpg" },
        stringPath("a key with an unpaired surrogate", "private/$identityId/photo\uD800.jpg"),
        identityPath("an identity path whose key has an unpaired surrogate") { "private/$it/photo\uDC00.jpg" },
        identityPath("an identity path that builds an empty key from the identity ID") { "" },
        identityPath("an identity path whose function returns null, as Java code can") { null },
        Source("an identity path whose function throws, naming the identity ID", "No folder for") {
            resolution(S3Path.fromIdentityId { throw IllegalStateException("No folder for $it") })
        },
        Source(
            "an identity path on a client with no identity ID provider",
            foreign = null,
            holdsSecret = false,
            cause = Cause.NONE
        ) {
            resolution(S3Path.fromIdentityId { "private/$it/photo.jpg" }, provider = null)
        },
        Source(
            "the app's identity ID provider failing",
            "The session expired.",
            holdsSecret = false,
            cause = Cause.RAW
        ) {
            resolution(
                S3Path.fromIdentityId { "private/$it/photo.jpg" },
                provider = IdentityIdProvider { throw IllegalStateException("The session expired.") }
            )
        },
        Source(
            "the app's identity ID provider returning an empty ID",
            foreign = null,
            holdsSecret = false,
            cause = Cause.NONE
        ) {
            resolution(S3Path.fromIdentityId { "private/$it/photo.jpg" }, provider = IdentityIdProvider { "" })
        },
        Source(
            "the app's identity ID provider returning null, as Java code can",
            foreign = null,
            holdsSecret = false,
            cause = Cause.NONE
        ) {
            resolution(S3Path.fromIdentityId { "private/$it/photo.jpg" }, provider = IdentityIdProvider { javaNull() })
        },
        // getUrl: its expiry check, its existence check's HEAD, and the presign's provider, endpoint and URL failures.
        Source("an expiry that isn't finite", null, cause = Cause.NONE, given = { listOf(key) }) {
            urlFailure(S3GetUrlOptions { expires = Duration.INFINITE })
        },
        // A HEAD has no body, so the SDK's modeled NotFound, which renders as "NotFound()", is all there is underneath.
        Source("getUrl's existence check of a missing object, a bodiless HEAD 404", "NotFound()", holdsSecret = false) {
            urlFailure(S3GetUrlOptions { validateObjectExistence = true }) { s3Response(404) }
        },
        Source(
            "the app's credentials provider failing while a URL is signed",
            "The session expired.",
            holdsSecret = false,
            cause = Cause.RAW
        ) {
            urlFailure(credentials = AwsCredentialsProvider { throw IllegalStateException("The session expired.") })
        },
        Source("an endpoint rule refusing a URL for a bucket ARN that names the identity", "Invalid ARN") {
            val arn = bucketInfo("arn:aws:s3:us-east-1:123456789012:private/$identityId", "us-east-1")
            urlFailure(S3GetUrlOptions { bucket = arn })
        },
        Source(
            "a presigned URL that java.net.URL can't hold, named by its scheme",
            "unknown protocol",
            holdsSecret = false
        ) {
            val endpoint = AmplifyS3ClientOptions {
                configureClient {
                    endpointUrl = Url.parse("ws://localhost:9000")
                    forcePathStyle = true
                }
            }
            urlFailure(clientOptions = endpoint)
        },
        // list: its option checks, its prefix's, the page's own checks, and S3's error for the list.
        Source("list's empty delimiter", null, cause = Cause.NONE, given = { listOf("private/$identityId/") }) {
            listFailure(S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("") })
        },
        Source(
            "list's delimiter with an unpaired surrogate",
            null,
            cause = Cause.NONE,
            given = { listOf("private/$identityId/") }
        ) {
            listFailure(S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("\uD83D") })
        },
        Source("list's page size below 1", null, cause = Cause.NONE, given = { listOf("private/$identityId/") }) {
            listFailure(S3ListOptions { pageSize = 0 })
        },
        identityPrefix("a listed identity prefix over 1,024 bytes") { "private/$it/" + "a".repeat(1_024) },
        identityPrefix("a listed identity prefix that starts with \"/\"") { "/private/$it/" },
        Source("a list page with an object without a key", null, cause = Cause.NONE, given = { listOf(listedKey) }) {
            listFailure { s3Response(200, listBody("<Contents><Key>$listedKey</Key></Contents><Contents/>")) }
        },
        Source(
            "a list page marked truncated without a token",
            null,
            cause = Cause.NONE,
            given = { listOf(listedKey) }
        ) {
            listFailure {
                s3Response(200, listBody("<IsTruncated>true</IsTruncated><Contents><Key>$listedKey</Key></Contents>"))
            }
        },
        Source("list's NoSuchBucket, whose message names the prefix", "cannot be listed") {
            listFailure {
                s3Response(
                    404,
                    s3ErrorXml("NoSuchBucket", "The bucket is gone, so private/$identityId/ cannot be listed")
                )
            }
        },
        // listAll: its repeated-token check, and a later page's failure; its other checks are list's.
        Source(
            "a listAll page that repeats an earlier page's token, which holds a key, as a server may build it",
            null,
            cause = Cause.NONE,
            given = { listOf(listedKey) }
        ) {
            listAllFailure(truncatedPage(listedKey), truncatedPage(listedKey))
        },
        Source("a listAll page's SlowDown after an earlier page, whose message names the prefix", "request rate") {
            listAllFailure(
                truncatedPage("token-2"),
                s3Response(503, s3ErrorXml("SlowDown", "Please reduce your request rate for private/$identityId/"))
            )
        },
        // remove: S3's errors for the DELETE, a 403 with the delete's own suggestion among them.
        Source("remove's AccessDenied, whose message names the principal and the object's ARN", "not authorized") {
            removeFailure {
                s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage.replace("GetObject", "DeleteObject")))
            }
        },
        Source("remove's NoSuchBucket, whose message names the key", "cannot be removed") {
            removeFailure {
                s3Response(404, s3ErrorXml("NoSuchBucket", "The bucket is gone, so $key cannot be removed"))
            }
        },
        // removeMany: S3's errors for a first batch that fails as a whole, its XML check and its response's own check.
        Source("removeMany's AccessDenied, whose message names the principal and the object's ARN", "not authorized") {
            removeManyFailure {
                s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage.replace("GetObject", "DeleteObject")))
            }
        },
        Source("removeMany's SlowDown, whose message names the key", "request rate") {
            removeManyFailure { s3Response(503, s3ErrorXml("SlowDown", "Please reduce your request rate for $key")) }
        },
        Source("a removeMany key that XML 1.0 can't carry", null, cause = Cause.NONE, given = { listOf(notXmlKey) }) {
            removeManyFailure(S3Path.fromString(notXmlKey))
        },
        Source(
            "a removeMany response with an entry without a key, beside the key's",
            null,
            cause = Cause.NONE,
            given = { listOf(key) }
        ) {
            removeManyFailure {
                s3DeleteResult("<Deleted><Key>$key</Key></Deleted><Deleted><DeleteMarker>true</DeleteMarker></Deleted>")
            }
        },
        // copy: S3's errors for the CopyObject, its size limit's own text among them, and the copy's two checks.
        Source("copy's NoSuchKey, whose Key element names the source key", "The specified key does not exist") {
            copyFailure {
                s3Response(404, s3ErrorXml("NoSuchKey", "The specified key does not exist.", extra = "<Key>$key</Key>"))
            }
        },
        Source("copy's AccessDenied, whose message names the principal and the source object's ARN", "not authorized") {
            copyFailure { s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage)) }
        },
        Source("copy's source over 5 GiB, whose message gives the limit", "maximum allowable", holdsSecret = false) {
            copyFailure {
                s3Response(
                    400,
                    s3ErrorXml(
                        "InvalidRequest",
                        "The specified copy source is larger than the maximum allowable size for a copy source: " +
                            "5368709120"
                    )
                )
            }
        },
        Source("copy's 200 whose body is S3's InternalError, whose message names the key", "We could not copy") {
            copyFailure { s3Response(200, s3ErrorXml("InternalError", "We could not copy $key.")) }
        },
        Source("a copy onto the source itself", null, cause = Cause.NONE, given = { listOf(key) }) {
            copyFailure(destination = S3Path.fromIdentityId { "private/$it/photo.jpg" })
        },
        Source(
            "copy from an access point ARN, which names the account",
            null,
            cause = Cause.NONE,
            given = { listOf(accessPointArn) }
        ) {
            copyFailure(S3CopyOptions { sourceBucket = bucketInfo(accessPointArn, "us-east-1") })
        },
        // Its text names the option instead of the name.
        Source(
            "copy to a fromOutputs name with an escape sequence",
            null,
            holdsSecret = false,
            cause = Cause.NONE,
            given = { listOf("vid$esc[2Jeos", "$esc") }
        ) {
            copyFailure(S3CopyOptions { destinationBucket = S3Bucket.fromOutputs("vid$esc[2Jeos") })
        },
        // Bucket resolution: the client's own errors, with nothing underneath.
        bucketReference("a fromOutputs name that buckets doesn't have", S3Bucket.fromOutputs("videos")),
        bucketReference(
            "a fromOutputs name with an escape sequence",
            S3Bucket.fromOutputs("vid$esc[2Jeos"),
            hidden = listOf("vid$esc[2Jeos", "$esc")
        ),
        bucketReference("a fromBucketInfo bucket with a blank name", bucketInfo(" ")),
        bucketReference("a fromBucketInfo bucket name with whitespace", bucketInfo("my photos")),
        bucketReference(
            "a fromBucketInfo bucket name with a control character",
            bucketInfo("my${Char(0)}photos"),
            hidden = listOf("my${Char(0)}photos", "${Char(0)}")
        ),
        // A region's texts quote the bucket name, so the name's control check has to come first.
        bucketReference(
            "a fromBucketInfo bucket name with an escape sequence, and a blank region",
            bucketInfo("my$esc[2Jphotos", ""),
            hidden = listOf("my$esc[2Jphotos", "$esc")
        ),
        bucketReference(
            "a fromBucketInfo region with an escape sequence",
            bucketInfo("my-photos", "eu-west-1$esc[2J"),
            hidden = listOf("eu-west-1$esc[2J", "$esc")
        ),
        bucketReference("a fromBucketInfo region outside [a-z0-9-]", bucketInfo("my-photos", "EU-WEST-1")),
        bucketReference("acceleration with a dotted bucket name", bucketInfo("my.photos"), accelerate = true),
        bucketReference(
            "acceleration with an upper-case buckets entry",
            S3Bucket.fromOutputs("legacy"),
            accelerate = true
        ),
        // The transfer store: a failed open's I/O and SQLite errors, a failed save's, load's and delete's, a damaged
        // store's, and the store's own failures, each for a store whose directory names the identity ID.
        Source("a store's lock file that java.io can't open, naming its path", "(Is a directory)") {
            storeFailure { store, location ->
                location.lockFile.mkdirs()
                store.open()
            }
        },
        Source("a store SQLite can't open, whose error quotes a path and a key", "unable to open") {
            val driver = object : SQLiteDriver {
                override fun open(fileName: String): SQLiteConnection =
                    throw IllegalStateException("Error code: 14, message: unable to open $localPath/$key")
            }
            storeFailure(driver) { store, _ -> store.open() }
        },
        Source("a store's failed save, whose SQLite error quotes the key", "constraint failed") {
            val driver = TestDriver().apply {
                failing = { sql ->
                    IllegalStateException("Error code: 19, message: constraint failed for $key")
                        .takeIf { sql.startsWith("INSERT INTO transfers") }
                }
            }
            storeFailure(driver) { store, _ -> store.upsert(testRecord("upload", key = key)) }
        },
        Source("a store's failed load, whose SQLite error quotes the key", "no such row for") {
            val driver = TestDriver().apply {
                failing = { sql ->
                    IllegalStateException("Error code: 1, message: no such row for $key")
                        .takeIf { sql.startsWith("SELECT rowid") }
                }
            }
            storeFailure(driver) { store, _ -> store.load() }
        },
        Source("a store's failed delete, whose SQLite error quotes the key", "locked for") {
            val driver = TestDriver().apply {
                failing = { sql ->
                    IllegalStateException("Error code: 5, message: locked for $key")
                        .takeIf { sql.startsWith("DELETE FROM transfers") }
                }
            }
            storeFailure(driver) { store, _ ->
                store.upsert(testRecord("upload", key = key))
                store.delete(TransferId("upload"))
            }
        },
        Source("a damaged store that can't be set aside, whose SQLite error quotes a path", "malformed at") {
            val driver = TestDriver().apply {
                failing = { IllegalStateException("Error code: 26, message: malformed at $localPath/$key") }
            }
            storeFailure(driver) { store, location ->
                // A directory with a file in it holds the name the store would be set aside as.
                location.directory.mkdirs()
                location.storeFile.writeText("not a database")
                val aside = File(location.storeFile.path + SQLiteTransferStore.CORRUPT_SUFFIX).apply { mkdirs() }
                File(aside, "kept").writeText("kept")
                store.open()
            }
        },
        storeOwnFailure("a store opened before the device's first unlock", userUnlocked = false) { store, _ ->
            store.open()
        },
        storeOwnFailure("a store whose directory can't be made, a file in its place") { store, location ->
            location.directory.writeText("not a directory")
            store.open()
        },
        storeOwnFailure("a closed store") { store, _ ->
            store.close()
            store.load()
        },
        // The coordinator: a duplicate ID, a transfer submitted once it stopped, a machine that throws, an Error from
        // the app's path function in an effect, and an effect cancelled without the coordinator.
        Source("a transfer submitted with another transfer's ID", null, cause = Cause.NONE, given = { listOf(key) }) {
            transferFailure { engine ->
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                val first = engine.submit(TestTransferMachine(engine.log, key = key))
                engine.submit(TestTransferMachine(engine.log, id = first.id, key = key))
            }
        },
        Source("a transfer submitted once its coordinator stopped", null, cause = Cause.NONE, given = { listOf(key) }) {
            transferFailure(stopped = true) { engine -> engine.submit(TestTransferMachine(engine.log, key = key)) }
        },
        Source("a machine whose step throws an exception that names the key", "No progress for") {
            transferFailure { engine ->
                engine.transport.script(PUT, moves(10, then = waitsFor(CompletableDeferred(), putSucceeds())))
                engine.submit(
                    TestTransferMachine(engine.log, key = key) {
                        if (it is TransferEvent.Progress) error("No progress for $key")
                    }
                )
            }
        },
        Source("a machine that finishes with a result of another kind", null, cause = Cause.NONE, given = {
            listOf(key)
        }) {
            transferFailure { engine ->
                val id = TransferId.random()
                val data = S3DownloadDataResult(S3Item(key), ByteArray(1))
                val machine = ScriptedMachine(id) {
                    listOf(TransferAction.Finish(Result.Success(TransferValue.Data(data))))
                }
                engine.submit(machine, id)
            }
        },
        Source("a path function that throws an Error naming the identity ID, in a transfer's effect", "Too deep for") {
            transferFailure { engine ->
                val path = S3Path.fromIdentityId { throw StackOverflowError("Too deep for $it") }
                engine.submit(
                    TestTransferMachine(engine.log, resolves = path),
                    context = testContext(IdentityIdProvider { identityId })
                )
            }
        },
        // Built directly: no effect of this PR's is cancelled from outside while its transfer runs.
        Source("an effect cancelled without its coordinator", null, cause = Cause.NONE, given = { listOf(key) }) {
            CoordinatorErrors.interrupted()
        },
        // A download's partial file on storage gone read-only, whose I/O error names its path.
        Source("a download sink that can't be cut before an attempt", "Read-only file system") {
            sinkFailure(checkpoint = false)
        },
        Source("a download sink that can't be forced at a checkpoint", "Read-only file system") {
            sinkFailure(checkpoint = true)
        },
        // The engine policy: what a transfer's request fails with once the retry policy has spent its budget, and an
        // upload's stall.
        Source("a transfer's request S3 throttles until its budget is spent, whose message names the key", "Slow on") {
            policyFailure(failed(sdkFailure(s3Response(503, s3ErrorXml("SlowDown", "Slow on $key")))))
        },
        Source("a download's request with no response, quoting a URL, until its budget is spent", "end of stream on") {
            val dropped = IOException("unexpected end of stream on $presignedUrl")
            policyFailure(failed(HttpException(dropped, HttpErrorCode.CONNECTION_CLOSED, true)), S3Action.DOWNLOAD)
        },
        Source("a transfer's request cancelled from outside, whose cancellation names the key", "Cancelled sending") {
            policyFailure(failed(ForeignCancellation(CancellationException("Cancelled sending $key"))))
        },
        Source(
            "a credentials provider that can't reach its service, until the budget is spent",
            "Cognito is unreachable",
            holdsSecret = false,
            cause = Cause.RAW
        ) {
            val unreachable = IllegalStateException("Cognito is unreachable.", UnknownHostException("cognito-identity"))
            policyFailure(failed(unreachable, providerFailure = unreachable))
        },
        Source("an upload that stalled", null, cause = Cause.NONE, given = { listOf(key) }) {
            transferFailure { engine ->
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                engine.submit(
                    TestTransferMachine(engine.log, key = key, stallTimeout = S3StallTimeout.Interval(1.seconds))
                )
            }
        },
        // The SDK transport (PR 19): Android's network messages (spike S10), okio's and OkHttp's (J2, J3), S3's texts
        // J4 found, an upload ID in S3's body, and the transport's, the inspector's and the header rules' own errors.
        Source("a host lookup failure on the device, which names an access point's host", "Unable to resolve host") {
            failure {
                throw HttpException(
                    UnknownHostException(
                        "Unable to resolve host \"$accessPointHost\": No address associated with " +
                            "hostname"
                    ),
                    retryable = true
                )
            }
        },
        Source("a refused connection on the device, naming the local address and port", "isConnected", false) {
            failure { throw DeviceFailures.refused }
        },
        Source("a certificate for another host, which names the host, the pin, the DN and the SANs", "not verified") {
            failure {
                throw HttpException(
                    SSLPeerUnverifiedException(
                        "Hostname $accessPointHost not verified: certificate: sha256/0Abc=, " +
                            "DN: CN=wrong.invalid, subjectAltNames: [wrong.invalid]"
                    ),
                    retryable = true
                )
            }
        },
        Source("okio's end of a chunk line, which can quote the response's bytes", "content=", holdsSecret = false) {
            val bytes = key.encodeToByteArray().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            failure { throw HttpException(java.io.EOFException("\\n not found: limit=0 content=$bytes…")) }
        },
        Source("a stale connection's end of stream, which names the virtual-hosted host", "end of stream on") {
            failure {
                throw HttpException(
                    IOException("unexpected end of stream on https://$accessPointHost/..."),
                    HttpErrorCode.CONNECTION_CLOSED,
                    true
                )
            }
        },
        Source("S3's 403 for an expired presigned request, its body naming the query's parameters", "Request has") {
            failure {
                s3Response(
                    403,
                    s3ErrorXml("AccessDenied", "Request has expired", extra = "<X-Amz-Expires>900</X-Amz-Expires>")
                )
            }
        },
        Source("S3's NoSuchUpload, whose body names the upload ID", uploadId, holdsSecret = false) {
            failure(S3Call.COMPLETE) {
                s3Response(
                    404,
                    s3ErrorXml(
                        "NoSuchUpload",
                        "The specified multipart upload does not exist.",
                        extra = "<UploadId>$uploadId</UploadId>"
                    )
                )
            }
        },
        Source(
            "a Create of the private key answered without an upload ID",
            null,
            cause = Cause.NONE,
            given = { listOf(key) }
        ) {
            val transport = testClient(engine = CapturingHttpEngine()).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), key, false)
            shouldThrow<AmplifyS3Exception> {
                transport.createMultipartUpload(CreateRequest(target, null, emptyMap(), null))
            }
        },
        Source(
            "a part of the private key answered without an ETag",
            null,
            cause = Cause.NONE,
            given = { listOf(key) }
        ) {
            val transport = testClient(engine = CapturingHttpEngine()).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), key, false)
            shouldThrow<AmplifyS3Exception> {
                transport.uploadPart(
                    PartRequest(target, uploadId, 1, 10),
                    UploadBody.Bytes(ByteArray(10), 0, 10),
                    ProgressCounter(AttemptTag(TransferId.random(), 1, 1), 10) {}
                )
            }
        },
        Source("an upload's file gone before the transport read it, named by its path", "No such file") {
            val gone = File(Files.createTempDirectory(identityId).toFile(), "photo.jpg")
            val transport = testClient(engine = CapturingHttpEngine()).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), key, false)
            val error = shouldThrow<Exception> {
                transport.putObject(
                    PutRequest(target, null, emptyMap(), null, 10),
                    UploadBody.FileRegion(gone, 0, 9),
                    ProgressCounter(AttemptTag(TransferId.random(), 0, 1), 10) {}
                )
            }.asThrown()
            RetryPolicy.mapped(failed(error), S3Action.UPLOAD)
        },
        Source("a downloaded body's write to a partial file on a full device", "No space left") {
            shouldThrow<AmplifyS3Exception> { copyBody(ByteStream.fromBytes(ByteArray(10)), fullDevice(), counter()) }
        },
        Source("a downloaded body's write on a full device, then its close naming the host", "No space left") {
            val body = object : ByteStream.SourceStream() {
                override val contentLength: Long = 10

                override fun readFrom(): SdkSource = object : SdkSource {
                    private val bytes = ByteArray(10).source()

                    override fun read(sink: SdkBuffer, limit: Long): Long = bytes.read(sink, limit)

                    override fun close(): Unit =
                        throw IOException("unexpected end of stream on https://$accessPointHost/")
                }
            }
            shouldThrow<AmplifyS3Exception> { copyBody(body, fullDevice(), counter()) }
        },
        Source("an upload's source missing, as the inspector finds it", "photo.jpg") {
            JvmFileInspector.refusalOf(File("$localPath/$key"))
        },
        Source(
            "a directory as an upload's source",
            null,
            cause = Cause.NONE,
            given = { listOf(sourceDirectory.path) }
        ) {
            JvmFileInspector.refusalOf(sourceDirectory)
        },
        Source("a metadata name a header can't hold", null, cause = Cause.NONE, given = { listOf("$key:") }) {
            checkNotNull(UploadHeaders.failure(mapOf("$key:" to "value"), null, null))
        },
        Source("a content type outside printable ASCII", null, cause = Cause.NONE, given = { listOf(contentType) }) {
            checkNotNull(UploadHeaders.failure(emptyMap(), contentType, null))
        },
        // The header rules PR 25 adds: metadata over S3's 2,048 bytes as sent, and a KMS key ID a header can't carry.
        Source("metadata over 2,048 bytes as sent, its value naming the key", null, cause = Cause.NONE, given = {
            listOf(key)
        }) {
            checkNotNull(UploadHeaders.failure(mapOf("caption" to key.repeat(70)), null, null))
        },
        Source(
            "a KMS key ID with a character a header can't carry, naming an account",
            null,
            cause = Cause.NONE,
            given = { listOf(kmsKeyId) }
        ) {
            checkNotNull(UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.awsKms(kmsKeyId)))
        },
        Source("an empty KMS key ID", null, holdsSecret = false, cause = Cause.NONE) {
            checkNotNull(UploadHeaders.failure(emptyMap(), null, S3ServerSideEncryption.awsKms("")))
        },
        Source("a Complete's InvalidPart, whose message names the key", "could not be found") {
            failure(S3Call.COMPLETE) {
                s3Response(
                    400,
                    s3ErrorXml("InvalidPart", "One or more of the specified parts could not be found: $key")
                )
            }
        },
        // The hold: a saved transfer in a process whose WorkManager can't be had, its getInstance failing as a
        // damaged work database would, naming the database's path.
        Source("a saved transfer whose WorkManager can't be had, the error naming a path", "Cannot open") {
            holdFailure(IllegalStateException("Cannot open $localPath/no_backup/androidx.work.workdb"))
        },
        // downloadData (PR 21): S3's 412 and 416 rows, and the download's own errors, the allocation's included.
        Source("S3's 412 to a resumed download, whose message names the key", "pre-conditions") {
            failure {
                s3Response(
                    412,
                    s3ErrorXml(
                        "PreconditionFailed",
                        "At least one of the pre-conditions you specified did not hold for $key",
                        extra = "<Condition>If-Match</Condition>"
                    )
                )
            }
        },
        Source("S3's 416 to a download, whose message names the key", "not satisfiable") {
            failure {
                s3Response(
                    416,
                    s3ErrorXml(
                        "InvalidRange",
                        "The requested range is not satisfiable for $key",
                        extra = "<RangeRequested>bytes=5000-</RangeRequested><ActualObjectSize>10</ActualObjectSize>"
                    )
                )
            }
        },
        Source("a downloadData range that starts below 0", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine -> engine.submitDownload(S3ByteRange.Closed(-1, 10), S3Path.fromString(key)) }
        },
        Source("a downloadData range that ends before it starts", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine -> engine.submitDownload(S3ByteRange.Closed(10, 1), S3Path.fromString(key)) }
        },
        Source("a downloadData object larger than one ByteArray", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine ->
                engine.transport.script(GET, serves(wholeObject(Int.MAX_VALUE - 7L), ByteArray(0)))
                engine.submitDownload(path = S3Path.fromString(key))
            }
        },
        Source("an OutOfMemoryError at downloadData's allocation, whose message names the key", "Failed to allocate") {
            downloadFailure { engine ->
                engine.transport.script(GET, serves(wholeObject(10), ByteArray(10)))
                val sink = DataSink { size -> throw OutOfMemoryError("Failed to allocate $size bytes for $key") }
                engine.submitDownload(path = S3Path.fromString(key), sink = sink)
            }
        },
        Source("an OutOfMemoryError growing downloadData's array, whose message names the key", "Failed to allocate") {
            downloadFailure { engine ->
                engine.transport.script(GET, serves(wholeObject(10, contentLength = null), ByteArray(10)))
                val sink = DataSink { size -> throw OutOfMemoryError("Failed to allocate $size bytes for $key") }
                engine.submitDownload(path = S3Path.fromString(key), sink = sink)
            }
        },
        // Gate S15: an OutOfMemoryError after the allocation, and the device's ceiling.
        Source("an OutOfMemoryError in downloadData's copy, whose message names the key", "Failed to allocate") {
            downloadFailure { engine ->
                val outOfMemory = OutOfMemoryError("Failed to allocate 8208 bytes reading $key")
                engine.transport.script(GET, servesCut(wholeObject(10), ByteArray(10), before = 4, outOfMemory))
                engine.submitDownload(path = S3Path.fromString(key))
            }
        },
        Source("a downloadData object past its sink's ceiling", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine ->
                engine.transport.script(GET, serves(wholeObject(10), ByteArray(10)))
                engine.submitDownload(path = S3Path.fromString(key), sink = DataSink(ceiling = { 5 }))
            }
        },
        // The SDK transport tells a GetObject's sink its response before the body: a partial file's I/O there.
        Source("a download sink that can't take a GetObject's response", "Read-only file system") {
            val readOnly = IOException("$localPath/.photo.jpg.part: Read-only file system")
            val sink = object : DownloadSink {
                override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = Unit

                override fun truncate(size: Long) = Unit

                override fun force() = Unit

                override fun respond(response: ObjectResponse): Unit = throw readOnly
            }
            val transport = testClient(engine = CapturingHttpEngine()).core.context.transport
            val target = ObjectTarget(ScopeKey.of("my-app-bucket", "us-east-1"), key, false)
            shouldThrow<AmplifyS3LocalFileException> {
                transport.getObject(GetRequest(target, null, null), sink, counter())
            }.asThrown() as AmplifyS3Exception
        },
        Source("a downloadData range that a whole object answers", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine ->
                engine.transport.script(GET, serves(wholeObject(10), ByteArray(10)))
                engine.submitDownload(S3ByteRange.Closed(5, 9), S3Path.fromString(key))
            }
        },
        // Built directly: its texts hold the status alone, never either ETag.
        Source("a downloadData object that changed again, by its ETag", null, cause = Cause.NONE, given = {
            listOf(key, ETAG_2)
        }) {
            DownloadErrors.changed(206)
        },
        Source("a cancelled downloadData", null, cause = Cause.NONE, given = { listOf(key) }) {
            downloadFailure { engine ->
                engine.submitDownload(path = S3Path.fromString(key)).also { it.operation.cancel() }
            }
        },
        // downloadFile (PR 22): the local file's checks and rename, the free space, the partial file and a cancel.
        Source(
            "a downloadFile local file in a directory that doesn't exist",
            null,
            cause = Cause.NONE,
            given = { listOf(key, localPath) }
        ) {
            fileDownloadFailure { engine ->
                engine.submitDownloadFile(File("$localPath/missing/photo.jpg"), path = S3Path.fromString(key))
            }
        },
        Source("a downloadFile local file under a file", null, cause = Cause.NONE, given = { listOf(localPath) }) {
            DownloadFileErrors.notADirectory()
        },
        Source("a directory at a downloadFile's local file", null, cause = Cause.NONE, given = { listOf(localPath) }) {
            DownloadFileErrors.directory()
        },
        Source(
            "a downloadFile local file whose name is too long",
            null,
            cause = Cause.NONE,
            given = { listOf(localPath, "a".repeat(256)) }
        ) {
            DownloadFileErrors.nameTooLong()
        },
        Source("a downloadFile directory the app can't write to, its errno naming it", "Permission denied") {
            DownloadFileErrors.unwritable(IOException("access $localPath/$key failed: EACCES (Permission denied)"))
        },
        Source("a downloadFile rename that fails, its errno naming the partial file", "Read-only file system") {
            DownloadFileErrors.moveFailed(
                IOException("rename $localPath/.photo.amplify-s3-id.jpg failed: EROFS (Read-only file system)")
            )
        },
        // Gate S13: another app's file at the local file, and a partial name a shared media folder refuses.
        Source(
            "a downloadFile local file another app made in a shared folder, its access errno naming it",
            null,
            cause = Cause.NONE,
            given = { listOf(localPath, key) }
        ) {
            // A regular file on FUSE, device major 0, in a folder another uid owns, that access(W_OK) refuses with EACCES.
            val status = { mode: Int -> StructStat(0x31, 1, mode, 1, 0, 0, 0, 9, 0, 0, 0, 4_096, 1) }
            val files = AndroidDownloadFiles(
                stat = { status(0x41F9) },
                lstat = { status(0x81B0) },
                access = { path, _ ->
                    if (path.endsWith("photo.jpg")) throw ErrnoException("access $path", 13)
                    true
                },
                uid = { 10_193 }
            )
            shouldThrow<AmplifyS3Exception> { files.checkDestination(File("$localPath/$key")) }
        },
        Source(
            "a downloadFile partial file name its folder refuses, its open naming it",
            null,
            cause = Cause.NONE,
            given = { listOf(localPath) }
        ) {
            val partial = PartialFileSink(File("$localPath/.photo.amplify-s3-id.bin")) {
                throw FileNotFoundException("${it.path}: open failed: EPERM")
                    .apply { initCause(ErrnoException("open", 1)) }
            }
            shouldThrow<AmplifyS3Exception> { partial.open() }
        },
        Source(
            "a downloadFile local file with a relative path",
            null,
            cause = Cause.NONE,
            given = { listOf(key, "files/$identityId") }
        ) {
            fileDownloadFailure { engine ->
                engine.submitDownloadFile(File("files/$identityId/photo.jpg"), path = S3Path.fromString(key))
            }
        },
        Source(
            "a downloadFile the free space can't take",
            null,
            cause = Cause.NONE,
            given = { listOf(key, sourceDirectory.path) }
        ) {
            fileDownloadFailure(available = 10) { engine ->
                // Held after its first bytes, so the free space's answer comes while the body does.
                engine.transport.script(GET, servesHeld(wholeObject(100), ByteArray(100), before = 10))
                engine.submitDownloadFile(File(sourceDirectory, "photo.jpg"), path = S3Path.fromString(key))
            }
        },
        Source("a partial file whose directory is gone at its first write, named by its path", "No such file") {
            val partial = PartialFileSink(File("$localPath/gone/.photo.amplify-s3-id.jpg"))
            shouldThrow<AmplifyS3Exception> { copyBody(ByteStream.fromBytes(ByteArray(10)), partial, counter()) }
        },
        Source(
            "a cancelled downloadFile",
            null,
            cause = Cause.NONE,
            given = { listOf(key, sourceDirectory.path) }
        ) {
            fileDownloadFailure { engine ->
                engine.submitDownloadFile(File(sourceDirectory, "photo.jpg"), path = S3Path.fromString(key))
                    .also { it.operation.cancel() }
            }
        },
        // uploadFile (PR 23): its own checks before and after its call returns, a file changed before a later attempt,
        // a cancel, S3's refusal of its PutObject, and another request's answer.
        Source("an upload of a relative file named as the key", null, cause = Cause.NONE, given = { listOf(key) }) {
            uploadFailure { client, _ -> client.uploadFile(S3Path.fromString(key), File(key)) }
        },
        Source("an upload's own stall timeout that isn't valid", null, cause = Cause.NONE, given = { listOf(key) }) {
            uploadFailure { client, _ ->
                val options = S3UploadFileOptions { progressStallTimeout = S3StallTimeout.Interval((-1).seconds) }
                client.uploadFile(S3Path.fromString(key), uploadSource("invalid-stall.jpg"), options)
            }
        },
        Source(
            "an upload whose file changed before its resume, under a path naming the identity ID",
            null,
            cause = Cause.NONE,
            given = { listOf(File(sourceDirectory, "changed.jpg").path, key) }
        ) {
            uploadFailure(waitsFor(CompletableDeferred(), putSucceeds())) { client, scheduler ->
                val local = uploadSource("changed.jpg")
                client.uploadFile(S3Path.fromString(key), local).also { operation ->
                    scheduler.advanceUntilIdle()
                    operation.pause()
                    scheduler.advanceUntilIdle()
                    local.writeBytes(ByteArray(100) { 1 })
                    local.setLastModified(local.lastModified() + 10_000)
                    operation.resume()
                }
            }
        },
        // uploadFile's multipart route (PR 25): a part S3 refuses, a file changed before a part, and a cancel.
        Source(
            "a multipart upload's part that S3 refuses, naming the principal and the object's ARN",
            "not authorized"
        ) {
            val refused = sdkFailure(s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage)))
            multipartUploadFailure({
                script(CREATE, returning("mpu-1"))
                script(UPLOAD_PART, throwing(refused))
                script(ABORT, returning(Unit))
            }) { client, _ ->
                client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, uploadSource("refused-part.jpg"))
            }
        },
        Source(
            "a multipart upload whose file changed before its part, under a path naming the identity ID",
            null,
            cause = Cause.NONE,
            given = { listOf(File(sourceDirectory, "changed-part.jpg").path, key) }
        ) {
            val created = CompletableDeferred<Unit>()
            multipartUploadFailure({
                script(CREATE, waitsFor(created, returning("mpu-1")))
                script(ABORT, returning(Unit))
            }) { client, scheduler ->
                val local = uploadSource("changed-part.jpg")
                client.uploadFile(S3Path.fromString(key), local).also {
                    scheduler.advanceUntilIdle()
                    local.writeBytes(ByteArray(100) { 1 })
                    local.setLastModified(local.lastModified() + 10_000)
                    created.complete(Unit)
                }
            }
        },
        Source("a cancelled multipart upload", null, cause = Cause.NONE, given = { listOf(key) }) {
            multipartUploadFailure({
                script(CREATE, returning("mpu-1"))
                script(UPLOAD_PART, waitsFor(CompletableDeferred(), returning("\"etag-1\"")))
                script(ABORT, returning(Unit))
            }) { client, scheduler ->
                client.uploadFile(S3Path.fromString(key), uploadSource("cancelled-multipart.jpg")).also { operation ->
                    scheduler.advanceUntilIdle()
                    operation.cancel()
                }
            }
        },
        // Its refusal of metadata names equal but for case (Swift's c7588e4c4), before any request.
        Source(
            "a multipart upload's metadata names equal but for case, their values naming the key",
            null,
            cause = Cause.NONE,
            given = { listOf(key, "Caption", "caption") }
        ) {
            multipartUploadFailure({}) { client, _ ->
                client.uploadFile(
                    S3Path.fromString(key),
                    uploadSource("case-names.jpg"),
                    S3UploadFileOptions { metadata = mapOf("Caption" to key, "caption" to key) }
                )
            }
        },
        // The transport's error for a Complete's 2xx that names no object (Swift's 107f92dfc), sent again on the
        // Complete's own 1 + 9: its text, the transport's own, holds no key.
        Source("a Complete whose 2xx names no object, its count spent", "names no object", holdsSecret = false) {
            multipartUploadFailure({
                script(CREATE, returning("mpu-1"))
                script(UPLOAD_PART, returning("\"etag-1\""))
                script(COMPLETE, *Array(10) { throwing(TransportErrors.completedWithoutETag()) })
                script(ABORT, returning(Unit))
            }) { client, _ ->
                client.uploadFile(S3Path.fromString(key), uploadSource("unnamed-object.jpg"))
            }
        },
        Source("a cancelled upload", null, cause = Cause.NONE, given = { listOf(key) }) {
            uploadFailure(waitsFor(CompletableDeferred(), putSucceeds())) { client, scheduler ->
                client.uploadFile(S3Path.fromString(key), uploadSource("cancelled.jpg")).also { operation ->
                    scheduler.advanceUntilIdle()
                    operation.cancel()
                }
            }
        },
        Source("an upload's PutObject that S3 refuses, naming the principal and the object's ARN", "not authorized") {
            val refused = sdkFailure(s3Response(403, s3ErrorXml("AccessDenied", accessDeniedMessage)))
            uploadFailure(throwing(refused)) { client, _ ->
                client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, uploadSource("refused.jpg"))
            }
        },
        // Built directly: only a coordinator's bug answers an upload's attempt with another request's result.
        Source("an upload's attempt answered with another request's result", null, cause = Cause.NONE, given = {
            listOf(key)
        }) {
            UploadMachine.otherAnswer()
        },
        // uploadData (PR 26): its checks before it returns, its staging and the room it needs, its staged copy's
        // failures, a stream's, a cancel, and the mapper's text for its requests. Its files are under a directory
        // whose path names the identity ID.
        Source("uploadData's key with a dot segment, naming the identity ID", null, cause = Cause.NONE, given = {
            listOf("private/$identityId/../photo.jpg")
        }) {
            uploadDataFailure { client, _ ->
                client.uploadData(S3Path.fromString("private/$identityId/../photo.jpg"), data)
            }
        },
        Source("uploadData's own stall timeout that isn't valid", null, cause = Cause.NONE, given = { listOf(key) }) {
            uploadDataFailure { client, _ ->
                val options = S3UploadDataOptions { progressStallTimeout = S3StallTimeout.Interval((-1).seconds) }
                client.uploadData(S3Path.fromString(key), data, options)
            }
        },
        Source("uploadData on a device without room for it", null, cause = Cause.NONE, given = {
            listOf(key, sourceDirectory.path)
        }) {
            uploadDataFailure(stagingFiles = JvmStagingFiles { 0 }) { client, _ ->
                client.uploadData(S3Path.fromIdentityId { "private/$it/photo.jpg" }, data)
            }
        },
        Source("uploadData's staging that fails, the file system's error naming the staged file", "Is a directory") {
            // A directory in the staged file's place, which can't be opened for writing.
            val inTheWay: suspend (EffectRequest) -> EffectOutcome = { request ->
                if (request is EffectRequest.Stage) request.file().mkdirs()
                perform(request)
            }
            uploadDataFailure(runEffect = inTheWay) { client, _ ->
                client.uploadData(S3Path.fromIdentityId { "private/$it/photo.jpg" }, data)
            }
        },
        Source("a stream that fails as it is staged, its error naming a path", "Broken pipe") {
            val broken = object : InputStream() {
                override fun read(): Int = throw IOException("Broken pipe reading $localPath/$key")
            }
            shouldThrow<AmplifyS3Exception> {
                stageData(StagingSource.Stream(broken), File(sourceDirectory, "stream.data"), JvmStagingFiles())
            }
        },
        Source(
            "a stream on a coordinator that keeps its records in memory",
            null,
            holdsSecret = false,
            cause = Cause.NONE
        ) {
            UploadDataErrors.streamNotStaged()
        },
        Source("uploadData's staged copy gone before its resume", null, cause = Cause.NONE, given = {
            listOf(key, sourceDirectory.path)
        }) {
            uploadDataFailure(waitsFor(CompletableDeferred(), putSucceeds())) { client, engine ->
                client.uploadData(S3Path.fromIdentityId { "private/$it/photo.jpg" }, data).also { operation ->
                    engine.dispatcher.scheduler.advanceUntilIdle()
                    operation.pause()
                    engine.dispatcher.scheduler.advanceUntilIdle()
                    val staging = engine.stagingDirectory(ScopeKey.of("my-app-bucket", "us-east-1"))
                    staging.listFiles()?.forEach { it.delete() }
                    operation.resume()
                }
            }
        },
        Source("uploadData's staged copy that can't be read, the inspector's error naming it", "Permission denied") {
            UploadDataErrors.ofStagedCopy(
                UploadSourceErrors.unreadable(IOException("EACCES (Permission denied): $localPath/$identityId.data"))
            )
        },
        Source("uploadData's staged copy gone before its body was read, named by its path", "No such file") {
            val gone = FileNotFoundException("$localPath/amplify-s3/$identityId.data (No such file or directory)")
            UploadDataErrors.ofStagedCopy(RetryPolicy.mapped(failed(gone), S3Action.UPLOAD_DATA))
        },
        Source("uploadData's request failing as nothing the mapper knows, naming the key", "Odd state for") {
            RetryPolicy.mapped(failed(IllegalStateException("Odd state for $key")), S3Action.UPLOAD_DATA)
        },
        Source("a cancelled uploadData", null, cause = Cause.NONE, given = { listOf(key, sourceDirectory.path) }) {
            uploadDataFailure(waitsFor(CompletableDeferred(), putSucceeds())) { client, engine ->
                client.uploadData(S3Path.fromIdentityId { "private/$it/photo.jpg" }, data).also { operation ->
                    engine.dispatcher.scheduler.advanceUntilIdle()
                    operation.cancel()
                }
            }
        },
        // The multipart upload machine's errors, for an upload of the private key from a file the app keeps: its own,
        // and the transport's two for a Create or a part answered without its result, which its guards raise too.
        multipartFailure("a file too large for a multipart upload", size = 10_000 * PART_SIZE * 1_024 + 1) {
            it.give(TransferEvent.Start)
        },
        multipartFailure("a multipart upload cancelled while its Create is in flight") {
            it.give(TransferEvent.Start, TransferEvent.Resolved(key), TransferEvent.Command(TransferCommand.CANCEL))
            it.answer(AttemptOutcome.Created("mpu-1"))
        },
        multipartFailure("a multipart upload S3 created without an upload ID") {
            it.give(TransferEvent.Start, TransferEvent.Resolved(key))
            it.answer(AttemptOutcome.Created(""))
        },
        multipartFailure("a part S3 took without an ETag") {
            it.uploadFirstPart(AttemptOutcome.UploadPart(""))
        },
        multipartFailure("a part's answer to a request the upload didn't send") {
            it.uploadFirstPart(AttemptOutcome.Put(PutOutcome("\"etag\"", null)))
        },
        // A closed client: its request APIs, its transfer APIs, and a transfer submitted as its client closed.
        Source("a closed client's request for the private key", null, cause = Cause.NONE, given = { listOf(key) }) {
            val client = testClient()
            client.close()
            client.getProperties(S3Path.fromString(key)).shouldBeFailure().error
        },
        Source("a closed client's upload of a local file", null, cause = Cause.NONE, given = {
            listOf(key, localPath)
        }) {
            val client = testClient()
            client.close()
            client.uploadFile(S3Path.fromString(key), File("$localPath/photo.jpg")).result().shouldBeFailure().error
        },
        Source("a closed client's uploadData of the private key", null, cause = Cause.NONE, given = { listOf(key) }) {
            val client = testClient()
            client.close()
            client.uploadData(S3Path.fromString(key), data).result().shouldBeFailure().error
        },
        Source("a transfer submitted as its client closed", null, cause = Cause.NONE, given = { listOf(key) }) {
            transferFailure { engine ->
                val closed = testContext(IdentityIdProvider { identityId }).apply { close() }
                engine.submit(TestTransferMachine(engine.log, key = key), context = closed)
            }
        },
        // Reattach (§5.17): what a record an earlier process saved ends with when no machine can go on from it, or
        // when it finished keeping no error, as a listing hands it out; its key names the identity ID, and its file is
        // under the app's files.
        Source("an upload saved in a state this version doesn't know", null, cause = Cause.NONE, given = { saved }) {
            reattachFailure(savedRecord(TransferKind.UPLOAD_FILE, StoredStatus.of("uploading")))
        },
        Source("a multipart upload saved in an unknown state", null, cause = Cause.NONE, given = { saved }) {
            val unknown = savedRecord(TransferKind.UPLOAD_FILE, StoredStatus.of("uploading"))
            reattachFailure(unknown.copy(uploadId = "mpu-1"))
        },
        Source("a download saved without its partial's name", null, cause = Cause.NONE, given = { saved }) {
            reattachFailure(savedRecord(TransferKind.DOWNLOAD_FILE, TransferStatus.IN_PROGRESS))
        },
        Source("a transfer of a kind this version doesn't know", null, cause = Cause.NONE, given = { saved }) {
            reattachFailure(savedRecord(StoredKind.of("upload_stream"), TransferStatus.IN_PROGRESS))
        },
        Source("a failed upload saved without its error", null, cause = Cause.NONE, given = { saved }) {
            reattachFailure(savedRecord(TransferKind.UPLOAD_FILE, TransferStatus.FAILED))
        },
        // Startup cleanup (§5.18): what such a record ends with when it had not run for 7 days, as a listing hands it
        // out.
        Source("an upload that had not run for 7 days, as a list hands it out", null, cause = Cause.NONE, given = {
            saved
        }) {
            reattachFailure(staleRecord(TransferKind.UPLOAD_FILE))
        },
        Source("a download that had not run for 7 days, as a list hands it out", null, cause = Cause.NONE, given = {
            saved
        }) {
            reattachFailure(staleRecord(TransferKind.DOWNLOAD_FILE))
        },
        // listTransfers (PR 29): a store before the device's first unlock, or one whose open fails naming a path;
        // WorkManager that can't be had; and a bug in a listing; each with a persisted transfer of the private key,
        // which the call would list, but for WorkManager's, whose refusal refuses that transfer too.
        lockedStoreList(),
        Source("a listTransfers call whose store's open fails, naming a path and the key", "Permission denied") {
            transfersListFailure(
                store = RecordingTransferStore(
                    failing = { it == "open" },
                    failure = { IOException("$localPath/$key: Permission denied") }
                )
            )
        },
        Source("a listTransfers call whose WorkManager can't be had, the error naming a path", "Cannot open") {
            transfersListFailure(
                holds = true,
                before = { engine ->
                    checkNotNull(engine.holds).unavailable =
                        IllegalStateException("Cannot open $localPath/no_backup/androidx.work.workdb")
                }
            )
        },
        Source("a listTransfers call whose listing throws an exception that names the key", "No room for") {
            transfersListFailure(
                after = { engine, transfer ->
                    engine.release(transfer.id)
                    engine.releaseQueues.single().trackFailure = { IllegalStateException("No room for $key") }
                }
            )
        }
    )

    // What a reattach source's record holds that no rendering may: its key and its local file's path.
    private val saved: List<String>
        get() = listOf(key, File(localPath, "saved.jpg").path)

    // A record an earlier process saved of [kind] in [status], of the private key from a file under the app's files,
    // without what a machine needs to go on from it but its kind and status.
    private fun savedRecord(kind: StoredKind, status: StoredStatus) = TransferRecord(
        id = TransferId.random(),
        revision = 1,
        sequence = 1,
        kind = kind,
        status = status,
        key = key,
        createdAtMs = EPOCH_MS,
        updatedAtMs = EPOCH_MS,
        localPath = File(localPath, "saved.jpg")
    )

    // A record of [kind] an earlier process saved running, with what its machine needs, last written 8 days ago,
    // which reattach rebuilds and startup cleanup then fails as stale.
    private fun staleRecord(kind: TransferKind): TransferRecord {
        val record = savedRecord(kind, TransferStatus.IN_PROGRESS).copy(updatedAtMs = EPOCH_MS - days(8))
        return if (kind == TransferKind.DOWNLOAD_FILE) {
            record.copy(partialName = DownloadDestination.partialName(checkNotNull(record.localPath), record.id))
        } else {
            record.copy(sourceSize = 10, sourceMtimeNs = 1, sourceCtimeNs = 1, sourceInode = 1, sourceDevice = 1)
        }
    }

    // What reattach ends [record] with, which an earlier process saved: the result a listing on an engine of its own
    // hands out once its store loads, which a record of a kind this version knows must be listed with; or, for a kind
    // it doesn't know, which no list shows, the error its failed record keeps for a later version. Startup cleanup's
    // abort of a multipart upload clears. The engine stops afterwards, and its end is checked.
    private suspend fun reattachFailure(record: TransferRecord): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler, RecordingTransferStore().apply { seed(record) })
        if (record.uploadId != null) engine.transport.script(ABORT, returning(Unit))
        val listing = CoroutineScope(engine.dispatcher).async {
            val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
            if (record.kind !is TransferKind) {
                listed.shouldBeEmpty()
                return@async null
            }
            listed shouldHaveSize 1
            when (val kind = listed.single().kind) {
                is S3Transfer.Kind.Upload -> kind.operation.result().shouldBeFailure().error
                is S3Transfer.Kind.Download -> kind.operation.result().shouldBeFailure().error
            }
        }
        scheduler.advanceUntilIdle()
        val error = listing.await() ?: checkNotNull(engine.store.stored.single().record.lastError).toException()
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // A listTransfers call whose SQLite store can't be opened before the device's first unlock, in a directory that
    // names the identity ID: the store's own text, with nothing underneath, must show neither that nor the key.
    private fun lockedStoreList(): Source {
        val directory = File(Files.createTempDirectory("transfer-store").toFile(), identityId)
        return Source(
            "a listTransfers call before the device's first unlock",
            null,
            cause = Cause.NONE,
            given = { listOf(directory.path, key) }
        ) {
            try {
                transfersListFailure(
                    stores = { scope, lane ->
                        SQLiteTransferStore(
                            scope,
                            directory = { directory },
                            lane = lane,
                            clock = clock,
                            logger = environment.logger,
                            userUnlocked = { false }
                        )
                    }
                )
            } finally {
                directory.parentFile?.deleteRecursively()
            }
        }
    }

    // What a listTransfers call fails with on an engine of its own, with [stores] if a source passes them, else
    // [store], and a hold if [holds]: [before] runs first, then a waiting persisted transfer of the private key is
    // submitted, which the call would list unless a WorkManager that can't be had refuses it too, then [after] runs,
    // all on a scheduler this drives. The engine stops afterwards, and its end is checked.
    private suspend fun transfersListFailure(
        holds: Boolean = false,
        store: RecordingTransferStore = RecordingTransferStore(),
        stores: (EngineHarness.(ScopeKey, CoroutineDispatcher) -> TransferStore)? = null,
        before: (EngineHarness) -> Unit = {},
        after: (EngineHarness, Submitted) -> Unit = { _, _ -> }
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler, store, stores = stores ?: { _, _ -> store }, holds = holds)
        before(engine)
        val transfer = engine.submit(
            TestTransferMachine(engine.log, key = key, persists = true, startsAttempt = false),
            persisted = true
        )
        scheduler.advanceUntilIdle()
        after(engine, transfer)
        val call = CoroutineScope(engine.dispatcher).async { engine.coordinator.listTransfers(engine.context) }
        scheduler.advanceUntilIdle()
        val error = call.await().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // What a saved transfer of the private key fails with when the hold's WorkManager can't be had: [error] is what
    // its getInstance threw. The engine stops afterwards, and its end is checked.
    private suspend fun holdFailure(error: Throwable): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler, holds = true)
        checkNotNull(engine.holds).unavailable = error
        val submitted = engine.submit(
            TestTransferMachine(engine.log, key = key, persists = true, startsAttempt = false),
            persisted = true
        )
        scheduler.advanceUntilIdle()
        val failure = submitted.operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return failure
    }

    // What a downloadFile transfer that [submit] submits on an engine of its own, whose volume has [available] bytes
    // free, fails with, on a scheduler this drives. The engine stops afterwards, and its end is checked.
    private suspend fun fileDownloadFailure(
        available: Long? = Long.MAX_VALUE,
        submit: (EngineHarness) -> FileDownloadSubmitted
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler, files = JvmDownloadFiles(available))
        val download = submit(engine)
        scheduler.advanceUntilIdle()
        val error = download.operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // What a downloadData transfer that [submit] submits on an engine of its own fails with, on a scheduler this
    // drives. The engine stops afterwards, and its end is checked.
    private suspend fun downloadFailure(submit: (EngineHarness) -> DownloadSubmitted): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler)
        val download = submit(engine)
        scheduler.advanceUntilIdle()
        val error = download.operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // An upload's failure on a client of a test engine of its own: [start] starts it, advancing the engine's
    // [scheduler] between its steps as it needs; the PutObjects answer as [answers] say. The engine stops afterwards,
    // and its end is checked.
    private suspend fun uploadFailure(
        vararg answers: Answer,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions {
            identityIdProvider =
                IdentityIdProvider { identityId }
        },
        start: (client: AmplifyS3Client, scheduler: TestCoroutineScheduler) -> S3Operation<S3UploadResult>
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler)
        if (answers.isNotEmpty()) engine.transport.script(PUT, *answers)
        val operation = start(testClient(options = options, runtime = engine.runtime), scheduler)
        scheduler.advanceUntilIdle()
        val error = operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        engine.checkEnd()
        return error
    }

    // A multipart upload's failure on a client of a test engine of its own whose threshold is 10 bytes, so a file of
    // 100 is one part: [script] scripts the transport; [start] starts it, advancing the engine's [scheduler] as needed.
    private suspend fun multipartUploadFailure(
        script: FakeTransport.() -> Unit,
        start: (client: AmplifyS3Client, scheduler: TestCoroutineScheduler) -> S3Operation<S3UploadResult>
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val engine = EngineHarness(scheduler)
        engine.transport.script()
        val options = AmplifyS3ClientOptions {
            identityIdProvider = IdentityIdProvider { identityId }
            multipartUploadThreshold = 10
        }
        val operation = start(testClient(options = options, runtime = engine.runtime), scheduler)
        scheduler.advanceUntilIdle()
        val error = operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        return error
    }

    // uploadData's 100 bytes.
    private val data = ByteArray(100)

    // An uploadData's failure on a client of a test engine of its own, whose files are under the source directory, so
    // their paths name the identity ID: [start] starts it, advancing the engine's scheduler as it needs; the PutObjects
    // answer as [answers] say, the volume's room is [stagingFiles]', and effects run as [runEffect] does.
    private suspend fun uploadDataFailure(
        vararg answers: Answer,
        stagingFiles: JvmStagingFiles = JvmStagingFiles(),
        runEffect: suspend (EffectRequest) -> EffectOutcome = ::perform,
        start: (client: AmplifyS3Client, engine: EngineHarness) -> S3Operation<S3UploadResult>
    ): AmplifyS3Exception {
        val scheduler = TestCoroutineScheduler()
        val files = Files.createTempDirectory(sourceDirectory.toPath(), identityId).toFile()
        val engine = EngineHarness(scheduler, runEffect = runEffect, directory = files, stagingFiles = stagingFiles)
        if (answers.isNotEmpty()) engine.transport.script(PUT, *answers)
        val options = AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { identityId } }
        val operation = start(testClient(options = options, runtime = engine.runtime), engine)
        scheduler.advanceUntilIdle()
        val error = operation.result().shouldBeFailure().error
        CoroutineScope(engine.dispatcher).launch { engine.runtime.shutdownForTests() }
        scheduler.advanceUntilIdle()
        return error
    }

    // A file of [size] bytes an app might upload, whose path names the identity ID.
    private fun uploadSource(name: String, size: Int = 100): File =
        File(sourceDirectory, name).apply { writeBytes(ByteArray(size)) }

    // What the retry policy fails a transfer's request for [action] with once [failure], each attempt's, counted, has
    // spent the request's budget.
    private fun policyFailure(failure: AttemptOutcome.Failed, action: S3Action = S3Action.UPLOAD): AmplifyS3Exception {
        val policy = RetryPolicy(Random(5))
        val budget = RetryBudget()
        repeat(20) {
            val decision = policy.decide(failure, action, countable = true, budget)
            if (decision is RetryDecision.Fail) return decision.error
        }
        error("The policy never failed the request.")
    }

    // What a real SDK call of the private key throws, as the SDK made it, when S3 answers each attempt with [response].
    private suspend fun sdkFailure(response: HttpResponse): Throwable {
        val client = testClient(engine = CapturingHttpEngine { response })
        val own = client.core.context.clients.client("us-east-1", accelerate = false)
        return shouldThrow<Exception> { S3Call.PUT.send(own, key) }.asThrown()
    }

    // The error a multipart upload of the private key, from a file under the app's files, finishes with once [drive]
    // has given it its events; the error must show neither.
    private fun multipartFailure(
        name: String,
        size: Long = 2 * PART_SIZE,
        drive: (MultipartUploadMachine) -> List<TransferAction>
    ): Source {
        val file = File("$localPath/photo.jpg")
        return Source(name, null, cause = Cause.NONE, given = { listOf(key, file.path) }) {
            val upload = MultipartUpload(
                id = TransferId.random(),
                kind = TransferKind.UPLOAD_FILE,
                path = S3Path.fromString(key),
                scope = ScopeKey.of("my-app-bucket", "us-east-1"),
                accelerate = false,
                contentType = UploadHeaders.DEFAULT_CONTENT_TYPE,
                metadata = emptyMap(),
                sse = null,
                stallTimeout = null,
                source = PartSource.OfFile(file, MultipartFixture.identity(size)),
                partSize = PART_SIZE
            )
            checkNotNull(finishedError(drive(MultipartUploadMachine(upload, watchdog = null))))
        }
    }

    // Creates the upload, then answers its first part's attempt with [outcome].
    private fun MultipartUploadMachine.uploadFirstPart(outcome: AttemptOutcome): List<TransferAction> {
        give(TransferEvent.Start, TransferEvent.Resolved(this@ErrorPrivacyTest.key))
        answer(AttemptOutcome.Created("mpu-1"))
        give(TransferEvent.Saved(WriteReason.UPLOAD_ID))
        val slot = checkNotNull(want)
        give(TransferEvent.SlotGranted(slot))
        return give(TransferEvent.AttemptEnded(slot, outcome, countable = true))
    }

    @Test
    fun `no error source puts a key, an identity ID, a presigned URL, a path or a foreign message in any rendering`() =
        runTest(timeout = 100.seconds) {
            // Given: every error source the client has, each with the foreign text it carries
            sources.forEach { source ->
                // When
                val error = source.error()

                // Then: no rendering holds a secret, the foreign text or what the client was given; the client's own
                // errors have no cause, and every other cause is a surrogate, except the app's own provider's
                // throwable, which stays the cause as it is (D25 (2)), so only the stack trace prints its message,
                // which holds no secret here
                withClue(source.name) {
                    val renderings = listOf(
                        error.message.orEmpty(),
                        error.localizedMessage.orEmpty(),
                        error.recoverySuggestion,
                        error.toString(),
                        error.stackTraceToString()
                    )
                    secrets.forEach { secret -> renderings.forEach { it shouldNotContain secret } }
                    val cause = error.cause
                    when (source.cause) {
                        Cause.NONE -> {
                            cause.shouldBeNull()
                            source.given().forEach { given -> renderings.forEach { it shouldNotContain given } }
                        }
                        Cause.REDACTED -> {
                            cause.shouldBeInstanceOf<RedactedCause>()
                            renderings.forEach { it shouldNotContain source.foreign!! }
                            generateSequence<Throwable>(cause) { it.cause }
                                .forEach { it.shouldBeInstanceOf<RedactedCause>() }
                        }
                        Cause.RAW -> {
                            cause.shouldBeInstanceOf<IllegalStateException>()
                            renderings.dropLast(1).forEach { it shouldNotContain source.foreign!! }
                            error.stackTraceToString() shouldContain source.foreign!!
                        }
                    }
                }
            }
        }

    @Test
    fun `each source's error underneath, or what the client was given, holds its foreign text and a secret`() =
        runTest(timeout = 100.seconds) {
            // Given: every error source
            sources.forEach { source ->
                // When: the error underneath is rendered, the response body the SDK kept included; for the client's
                // own errors, which have none, what the client was given as it resolved
                val error = source.error()
                val rendered = if (source.cause == Cause.NONE) {
                    source.given().joinToString("\n")
                } else {
                    val original = (error.cause as? RedactedCause)?.original() ?: error.cause!!
                    generateSequence(original) { it.cause }.joinToString("\n") { it.toString() } +
                        ((original as? ServiceException)?.httpResponse?.body as? HttpBody.Bytes)?.bytes()
                            ?.decodeToString()
                            .orEmpty()
                }

                // Then: it holds the foreign text, and a secret where the source says so, so the suite checks something
                withClue(source.name) {
                    if (source.cause != Cause.NONE) rendered shouldContain source.foreign!!
                    secrets.any { it in rendered } shouldBe source.holdsSecret
                }
            }
        }
}
