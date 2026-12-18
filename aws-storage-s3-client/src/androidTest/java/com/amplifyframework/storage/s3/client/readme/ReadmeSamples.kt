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
@file:OptIn(ExperimentalAmplifyApi::class)
// The else branches follow the README's advice for the types a minor release may extend.
@file:Suppress("REDUNDANT_ELSE_IN_WHEN")

package com.amplifyframework.storage.s3.client.readme

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Process
import android.util.Log
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import aws.sdk.kotlin.services.s3.paginators.listObjectsV2Paginated
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.auth.CognitoCredentialsProvider
import com.amplifyframework.auth.cognito.AWSCognitoAuthPlugin
import com.amplifyframework.auth.cognito.result.AWSCognitoAuthSignOutResult
import com.amplifyframework.core.Amplify
import com.amplifyframework.core.configuration.AmplifyOutputs
import com.amplifyframework.foundation.AndroidLogSink
import com.amplifyframework.foundation.credentials.toAwsCredentialsProvider
import com.amplifyframework.foundation.logging.AmplifyLogging
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Bucket
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3GetUrlOptions
import com.amplifyframework.storage.s3.client.S3ListOptions
import com.amplifyframework.storage.s3.client.S3ListTransfersOptions
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3UploadFileOptions
import com.amplifyframework.storage.s3.client.S3UploadResult
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The README's Kotlin samples, compiled with the device tests and never run; each `region README` is one of the
// README's Kotlin blocks, in its order, which ReadmeSamplesTest checks.

private const val TAG = "MyApp"

// The app's generated resources, which the samples name as an app does.
@Suppress("ClassName", "ktlint:standard:class-naming", "ktlint:standard:property-naming") // R's own names.
private object R {
    object raw {
        const val amplify_outputs = 0
    }
}

// region README
class MyApplication : Application() {
    private val appScope = MainScope()

    // Built here, so that a process WorkManager starts in the background has it too.
    lateinit var storage: AmplifyS3Client

    override fun onCreate() {
        super.onCreate()
        Amplify.addPlugin(AWSCognitoAuthPlugin())
        Amplify.configure(AmplifyOutputs(R.raw.amplify_outputs), this)
        // With several processes, do this and the listing below only in the one that runs WorkManager's workers.
        storage = createStorage()
        // Once per bucket the app transfers in; null is the default bucket.
        for (bucket in listOf(null, S3Bucket.fromOutputs("archive"))) {
            appScope.launch { handleSavedTransfers(storage, bucket) }
        }
    }

    /** A client for amplify_outputs' buckets, signed with the Amplify Auth session's credentials. */
    fun createStorage(): AmplifyS3Client {
        val cognito = CognitoCredentialsProvider()
        return AmplifyS3Client(
            context = this,
            credentialsProvider = cognito.toAwsCredentialsProvider(),
            clientConfiguration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(this, R.raw.amplify_outputs),
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider { cognito.getIdentityId() }
            }
        )
    }
}
// endregion

fun configurationInCode(): AmplifyS3ClientConfiguration {
    // region README
    val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-media",
        buckets = mapOf("archive" to S3BucketInfo(bucketName = "my-app-archive", region = "eu-west-1"))
    )
    // endregion
    return configuration
}

fun optionsWithAStallTimeout(cognito: CognitoCredentialsProvider): AmplifyS3ClientOptions {
    // region README
    val options = AmplifyS3ClientOptions {
        identityIdProvider = IdentityIdProvider { cognito.getIdentityId() }
        // Fail an upload that sends nothing for 2 minutes.
        progressStallTimeout = S3StallTimeout.Interval(2.minutes)
        // The SDK client's settings, which reach the request APIs, not the transfers.
        configureClient { retryStrategy { maxAttempts = 5 } }
    }
    // endregion
    return options
}

// The app's own worker.
class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): ListenableWorker.Result = ListenableWorker.Result.success()
}

// region README
class MyWorkApplication :
    Application(),
    Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(MyWorkerFactory()).build()
}

class MyWorkerFactory : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? = when (workerClassName) {
        SyncWorker::class.java.name -> SyncWorker(appContext, workerParameters)
        // Every other worker, AmplifyS3Client's included: null lets WorkManager create it.
        else -> null
    }
}
// endregion

suspend fun uploadAndDownload(context: Context, storage: AmplifyS3Client) {
    // region README
    val upload = storage.uploadFile(
        path = S3Path.fromIdentityId { identityId -> "media/$identityId/photo.jpg" },
        local = File(context.filesDir, "photo.jpg"),
        options = S3UploadFileOptions { contentType = "image/jpeg" }
    )
    coroutineScope {
        // The latest snapshot, then each change; the flow ends after the last one.
        launch { upload.progress.collect { Log.d(TAG, "${it.state} ${it.fractionCompleted}") } }
        when (val uploaded = upload.result()) {
            is Result.Success -> Log.i(TAG, "Uploaded, ETag ${uploaded.data.item.eTag}")
            is Result.Failure -> Log.w(TAG, "The upload failed: ${uploaded.error}")
        }
    }

    // A file the app can download again goes to cacheDir, which isn't backed up.
    val download = storage.downloadFile(
        path = S3Path.fromIdentityId { identityId -> "media/$identityId/report.pdf" },
        local = File(context.cacheDir, "report.pdf")
    )
    when (val downloaded = download.result()) {
        is Result.Success -> Log.i(TAG, "Downloaded ${downloaded.data.localFile.length()} bytes")
        is Result.Failure -> Log.w(TAG, "The download failed: ${downloaded.error}")
    }
    // endregion
}

// region README
/** Downloads into [local] in a shared folder, such as Download/, then has MediaStore list it. */
suspend fun downloadToSharedStorage(context: Context, storage: AmplifyS3Client, local: File) {
    val download = storage.downloadFile(S3Path.fromIdentityId { identityId -> "media/$identityId/report.pdf" }, local)
    if (download.result() is Result.Success) {
        // A file written by path stays out of MediaStore's listings until it is scanned.
        MediaScannerConnection.scanFile(context, arrayOf(local.path), null, null)
    }
}
// endregion

suspend fun requests(storage: AmplifyS3Client) {
    // region README
    val photo = S3Path.fromIdentityId { identityId -> "media/$identityId/photo.jpg" }

    // A URL that anyone who has it can use to download the object for an hour, or until the credentials that signed
    // it expire, if that is sooner.
    val url = storage.getUrl(photo, S3GetUrlOptions { expires = 1.hours })

    val properties = storage.getProperties(photo)

    val photos = S3Path.fromIdentityId { identityId -> "media/$identityId/photos/" }
    val page = storage.list(photos, S3ListOptions { pageSize = 100 })
    val everything = storage.listAll(photos)

    // NonCancellable keeps each outcome when the caller may be cancelled: S3 may have made the change anyway.
    val removed = withContext(NonCancellable) { storage.remove(photo) }
    val removedMany = withContext(NonCancellable) {
        storage.removeMany(
            listOf(
                S3Path.fromIdentityId { identityId -> "media/$identityId/a.jpg" },
                S3Path.fromIdentityId { identityId -> "media/$identityId/b.jpg" }
            )
        )
    }

    val copied = withContext(NonCancellable) {
        storage.copy(
            source = S3Path.fromIdentityId { identityId -> "media/$identityId/a.jpg" },
            destination = S3Path.fromIdentityId { identityId -> "media/$identityId/copy-of-a.jpg" }
        )
    }
    // endregion
}

// The app's own handling of the results.
private fun onUpload(transfer: S3Transfer, result: Result<S3UploadResult, AmplifyS3Exception>) = Unit

private fun onDownload(transfer: S3Transfer, result: Result<S3DownloadResult, AmplifyS3Exception>) = Unit

// region README
/** At launch, once per bucket: earlier processes' transfers, and the results that no handle got. */
suspend fun handleSavedTransfers(storage: AmplifyS3Client, bucket: S3Bucket?) {
    val transfers = when (val listed = storage.listTransfers(S3ListTransfersOptions { this.bucket = bucket })) {
        is Result.Success -> listed.data
        is Result.Failure -> {
            // The store can't be read now, or WorkManager isn't initialized: the next call tries again.
            Log.w(TAG, "Couldn't list the saved transfers: ${listed.error}")
            return
        }
    }
    coroutineScope {
        for (transfer in transfers) {
            // A finished transfer's result is there at once, and is listed only once: handle each.
            when (val kind = transfer.kind) {
                is S3Transfer.Kind.Upload -> launch { onUpload(transfer, kind.operation.result()) }
                is S3Transfer.Kind.Download -> launch { onDownload(transfer, kind.operation.result()) }
                else -> Unit
            }
        }
    }
}
// endregion

// region README
/** Cancels the transfers in [buckets] and waits for each to end; cancelling the caller doesn't stop it halfway. */
suspend fun cancelTransfers(storage: AmplifyS3Client, buckets: List<S3Bucket?>) = withContext(NonCancellable) {
    val operations = buckets.flatMap { bucket ->
        when (val listed = storage.listTransfers(S3ListTransfersOptions { this.bucket = bucket })) {
            is Result.Success -> listed.data
            is Result.Failure -> throw listed.error
        }
    }.mapNotNull { transfer ->
        when (val kind = transfer.kind) {
            is S3Transfer.Kind.Upload -> kind.operation
            is S3Transfer.Kind.Download -> kind.operation
            else -> null
        }
    }
    operations.forEach { it.cancel() }
    // Each was cancelled above, so this waits only for the slowest to end.
    operations.map { async { it.result() } }.awaitAll()
}

/** Cancels the user's transfers, signs the user out, then closes the client and creates the next one. */
suspend fun signOut(app: MyApplication) = withContext(NonCancellable) {
    // NonCancellable, so that cancelling the caller can't stop the sign-out halfway.
    val storage = app.storage
    cancelTransfers(storage, listOf(null, S3Bucket.fromOutputs("archive")))
    val result = suspendCoroutine { continuation -> Amplify.Auth.signOut { continuation.resume(it) } }
    // Still signed in, and the client is still open: calling this again retries.
    check(result is AWSCognitoAuthSignOutResult && result.signedOutLocally) { "The sign-out failed." }
    storage.close()
    app.storage = app.createStorage()
}
// endregion

suspend fun keysOfABucket(storage: AmplifyS3Client): List<String> {
    // region README
    val keys = mutableListOf<String>()
    storage.s3Client.listObjectsV2Paginated { bucket = "my-app-media" }.collect { page ->
        keys += page.contents.orEmpty().mapNotNull { it.key }
    }
    // endregion
    return keys
}

fun addALogSink() {
    // region README
    // In Application.onCreate, before the first client is created.
    AmplifyLogging.addSink(AndroidLogSink(LogLevel.Debug))
    // endregion
}

// region README
class DebugActivity : Activity() {
    // Set by a debug-only control.
    var killWhenHidden = false

    override fun onStop() {
        super.onStop()
        // A SIGKILL, as the low-memory killer sends: no callback runs, and nothing is saved.
        if (killWhenHidden) Process.killProcess(Process.myPid())
    }
}
// endregion
