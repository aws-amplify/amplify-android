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
import androidx.annotation.CheckResult
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.api.closeShell
import com.amplifyframework.storage.s3.client.internal.api.copyShell
import com.amplifyframework.storage.s3.client.internal.api.downloadDataShell
import com.amplifyframework.storage.s3.client.internal.api.downloadFileShell
import com.amplifyframework.storage.s3.client.internal.api.getPropertiesShell
import com.amplifyframework.storage.s3.client.internal.api.getUrlShell
import com.amplifyframework.storage.s3.client.internal.api.listAllShell
import com.amplifyframework.storage.s3.client.internal.api.listShell
import com.amplifyframework.storage.s3.client.internal.api.listTransfersShell
import com.amplifyframework.storage.s3.client.internal.api.removeManyShell
import com.amplifyframework.storage.s3.client.internal.api.removeShell
import com.amplifyframework.storage.s3.client.internal.api.uploadDataShell
import com.amplifyframework.storage.s3.client.internal.api.uploadFileShell
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.createClient
import java.io.File

/**
 * A client for a default bucket and region, and the other buckets its operations name, whose uploads and file
 * downloads survive process death; thread-safe.
 *
 * Construction does no I/O on the calling thread; then, in the background, in the process that runs WorkManager's
 * workers, it asks for WorkManager, which must be initialised by then (a `Configuration.Provider` initialises it on
 * demand), and resumes the saved transfers that were running in each configured bucket. Its credentials provider must
 * answer from construction on, since a resumed transfer can sign its first request at once: with Amplify Auth, build
 * the client after `Amplify.configure`. A client built before the device's first unlock asks for nothing, and saved
 * transfers resume at the first need after it. Create the clients an app transfers with in `Application.onCreate` and
 * keep them referenced, so work WorkManager resumes after a process death finds their credentials: a client the GC
 * collects counts as closed.
 */
@ExperimentalAmplifyApi
class AmplifyS3Client internal constructor(
    context: Context,
    credentialsProvider: AwsCredentialsProvider<AwsCredentials>,
    clientConfiguration: AmplifyS3ClientConfiguration,
    options: AmplifyS3ClientOptions,
    // Tests pass their own engine, registry, directory and logger.
    dependencies: ClientDependencies
) {
    /**
     * Creates a client for [clientConfiguration]'s default bucket and region.
     *
     * @param context Any context; the client keeps only its application context.
     * @param credentialsProvider Signs every request unless `configureClient` replaces it; must answer from
     *   construction on, as a resumed transfer can sign its first request at once, must be safe to call concurrently
     *   and must not block, since it can run on the main thread. Any failure of it, even its own
     *   `CancellationException` while the operation isn't cancelled, is [AmplifyS3CredentialsException].
     * @param clientConfiguration The default bucket and region, and the buckets [S3Bucket.fromOutputs] names.
     * @param options Client tuning; every field has a default.
     * @throws AmplifyS3ValidationException for an invalid configuration value or option (checked in the documented
     *   order), or a `configureClient` that changes the region or turns on acceleration.
     * @throws AmplifyS3ConfigurationException if the S3 SDK client cannot be built.
     */
    @Throws(AmplifyS3Exception::class)
    @JvmOverloads
    constructor(
        context: Context,
        credentialsProvider: AwsCredentialsProvider<AwsCredentials>,
        clientConfiguration: AmplifyS3ClientConfiguration,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()
    ) : this(context, credentialsProvider, clientConfiguration, options, ClientDependencies())

    /**
     * The SDK client for `clientConfiguration.region`, with `configureClient` applied. [close] doesn't close it, and
     * the client's own requests use copies of it, so close it at most once, and only when done with it.
     */
    val s3Client: S3Client

    internal val core: ClientCore

    init {
        // The runtime and the context hold this client only weakly, to see whether the GC has collected it, and the
        // runtime holds its context weakly too, so providers that reach this client don't keep it alive (D36).
        val parts = createClient(context, credentialsProvider, clientConfiguration, options, dependencies, owner = this)
        s3Client = parts.s3Client
        core = parts.core
    }

    /**
     * Uploads [local], an absolute path, to [path]; returns at once and never fails at the call: every error comes
     * through `result()`. Persisted and resumed after a process death; multipart above `multipartUploadThreshold`,
     * whose abort after a failure or a cancel `result()` doesn't wait for; [local] must not change. Two metadata names
     * equal but for case fail a multipart upload with [AmplifyS3ValidationException] before any request. After a
     * restart, one that isn't paused, has no multipart upload S3 began, and hadn't run for more than 7 days fails with
     * [AmplifyS3TransferException]. One whose [local] changed fails with [AmplifyS3LocalFileException], as does one
     * whose [local] is gone, unless it is paused: that one is checked again at its resume. One whose multipart upload
     * S3 has every part of checks [local] once more before its CompleteMultipartUpload, paused or not, where a changed
     * or missing file fails it and aborts its multipart upload, unless the restart's check failed it first: S3's parts
     * then complete it without the file.
     */
    @JvmOverloads
    fun uploadFile(
        path: S3Path,
        local: File,
        options: S3UploadFileOptions = S3UploadFileOptions.defaults()
    ): S3Operation<S3UploadResult> = uploadFileShell(path, local, options)

    /**
     * Uploads [data] to [path]: staged into a file the client owns, then uploaded and persisted as [uploadFile] uploads
     * a file; returns at once and never fails at the call. [data] is read after the call returns, while it is staged
     * or, when the client can't use its transfer store, for the whole upload: don't change it until the transfer
     * finishes. A `fromIdentityId` key resolves first, before anything is written, so an identity ID provider that
     * fails, or a key it builds that isn't valid, writes nothing. Staging needs room for [data]: if the device reports
     * less, counting from API 26 the cache the system may clear, as [downloadFile]'s check does, the upload fails with
     * [AmplifyS3LocalFileException] before writing anything; one that runs out of room while it stages fails with it
     * too. It is [S3TransferState.WAITING] while its key resolves and it is staged, or [S3TransferState.PAUSED] if
     * paused meanwhile, and the staging runs on; a pause or a resume then carries over to the upload. The staged copy
     * is kept while the upload is paused, and deleted once the result is saved; one that goes missing, changes or can't
     * be read during the upload, after the app restarts included, fails it with [AmplifyS3LocalFileException].
     */
    @JvmOverloads
    fun uploadData(
        path: S3Path,
        data: ByteArray,
        options: S3UploadDataOptions = S3UploadDataOptions.defaults()
    ): S3Operation<S3UploadResult> = uploadDataShell(path, data, options)

    /**
     * Downloads [path], or a range of it, into [local], an absolute path, the bytes as S3 stores them, not decoded for
     * a Content-Encoding such as gzip; returns at once, never fails at the call. The bytes go to a hidden file beside
     * [local], which one rename puts in place once every byte has arrived, replacing a file or a symbolic link there,
     * not what it points to, but never a directory, so a failed download leaves [local] as it was. Before anything is
     * sent, [local]'s name must be at most 255 bytes of UTF-8, its directory must exist and the app must be able to
     * write a file of that name there, which a shared media folder such as Pictures allows only for a name of its
     * media type, and a file already there must be one the app may replace; after the first response, its volume must
     * have room for the rest. Else the download fails with [AmplifyS3LocalFileException]. The hidden file is backed up
     * with its directory, as filesDir is by default: for large or re-downloadable files, use cacheDir or
     * noBackupFilesDir. Persisted: a pause keeps the bytes received and a resume continues from them, pinned to one
     * ETag: if the object changed, the download starts over once for the new version, whose ETag the result's item has,
     * and fails with [AmplifyS3ServiceException] if it changes again. Once every byte has arrived, a pause does
     * nothing, and a cancel waits for the file to be put in place: the download completes if the rename succeeds, and
     * ends cancelled if it fails. After a restart, one that isn't paused or putting its file in place and hadn't run
     * for more than 7 days fails with [AmplifyS3TransferException].
     */
    @JvmOverloads
    fun downloadFile(
        path: S3Path,
        local: File,
        options: S3DownloadFileOptions = S3DownloadFileOptions.defaults()
    ): S3Operation<S3DownloadResult> = downloadFileShell(path, local, options)

    /**
     * Downloads [path], or a range of it, into memory, the bytes as S3 stores them, not decoded for a Content-Encoding
     * such as gzip; returns at once, never fails at the call. A pause keeps the bytes received and a resume continues
     * from them, pinned to one ETag: if the object changed, the download starts over once for the new version, whose
     * ETag the result's item has, and fails with [AmplifyS3ServiceException] if it changes again. The bytes are held
     * in one `ByteArray`. An object or range larger than half of `Runtime.maxMemory()` or an eighth of the device's
     * RAM, whichever is less, fails with [AmplifyS3ValidationException] before it is allocated, as does one the app's
     * memory can't hold: use [downloadFile] for it. That is, for example, 96 MiB for an app with a 192 MiB heap,
     * 288 MiB with a 576 MiB `largeHeap`, and at most about 120 MiB on a device with 1 GB of RAM, where the system can
     * still kill the app, with no error, while it holds a large download. The ceiling is per download: the arrays of
     * downloads running at once, up to four per bucket, and of paused ones add up. A response with neither
     * `Content-Length` nor `Content-Range`, which S3 always sends, can fail above a third of the ceiling. Not
     * persisted, never listed, and cancelled once nothing references its operation or a progress collector, when the
     * GC notices, so [S3Operation.cancel] one you no longer need.
     */
    @CheckResult
    @JvmOverloads
    fun downloadData(
        path: S3Path,
        options: S3DownloadDataOptions = S3DownloadDataOptions.defaults()
    ): S3Operation<S3DownloadDataResult> = downloadDataShell(path, options)

    /**
     * Presigns a GET or PUT URL; sends nothing, except one HeadObject for a GET with `validateObjectExistence`. Anyone
     * who has the URL can use it until `expiresAt`, so treat it as a secret. It stops working when the credentials that
     * signed it expire, even before `expiresAt`.
     */
    suspend fun getUrl(
        path: S3Path,
        options: S3GetUrlOptions = S3GetUrlOptions.defaults()
    ): Result<S3GetUrlResult, AmplifyS3Exception> = getUrlShell(path, options)

    /**
     * One ListObjectsV2 page of the objects whose keys start with [path], used as given, so "photos" also lists
     * "photos2/a.jpg"; to list a whole bucket, use [s3Client].
     */
    suspend fun list(
        path: S3Path,
        options: S3ListOptions = S3ListOptions.defaults()
    ): Result<S3ListResult, AmplifyS3Exception> = listShell(path, options)

    /**
     * Reads every page for [path], a prefix used as given, as [list] does, until S3 sends no continuation token, and
     * returns them together, held in memory; any page's failure fails the call. The pages are separate requests, so an
     * object written or removed meanwhile may or may not be listed.
     */
    suspend fun listAll(
        path: S3Path,
        options: S3ListAllOptions = S3ListAllOptions.defaults()
    ): Result<S3ListAllResult, AmplifyS3Exception> = listAllShell(path, options)

    /**
     * One DeleteObject; a missing object is success, as S3 answers it. The item holds the key and, in a versioned
     * bucket, the version ID of the delete marker S3 adds. A cancelled caller gets `CancellationException`, though S3
     * may have removed the object: to keep the outcome, call it in `withContext(NonCancellable)`.
     */
    suspend fun remove(
        path: S3Path,
        options: S3RemoveOptions = S3RemoveOptions.defaults()
    ): Result<S3Item, AmplifyS3Exception> = removeShell(path, options)

    /**
     * DeleteObjects per 1,000 keys, in order, as given: S3 reports a missing object removed, and a path with a
     * character XML 1.0 can't carry, such as U+0001, is a validation error, though [remove] can delete it. Fails only
     * when no batch's outcome is known: before any request (a closed client, the bucket, a path, a provider), or when
     * the first batch fails as a whole, which may still have deleted some of its keys; a later batch's failure is in
     * the result. A cancelled caller gets `CancellationException`, though S3 may have removed the keys of the batch in
     * flight and of every batch before it: to keep the outcome, call it in `withContext(NonCancellable)`.
     */
    suspend fun removeMany(
        paths: List<S3Path>,
        options: S3RemoveManyOptions = S3RemoveManyOptions.defaults()
    ): Result<S3RemoveManyResult, AmplifyS3Exception> = removeManyShell(paths, options)

    /**
     * One CopyObject, sent to the destination's region, metadata copied, and in a general purpose bucket tags and
     * annotations too; a destination with the source's bucket name and key, or a source bucket given as an ARN, is a
     * validation error, and S3 refuses a source over 5 GiB, with no multipart copy, and a tagged source copied into a
     * directory bucket. The item holds the copy's key, last-modified date, ETag and version ID, not its size, content
     * type or metadata, which [getProperties] reads. A cancelled caller gets `CancellationException`, though S3 may
     * have made the copy: to keep the outcome, call it in `withContext(NonCancellable)`.
     */
    suspend fun copy(
        source: S3Path,
        destination: S3Path,
        options: S3CopyOptions = S3CopyOptions.defaults()
    ): Result<S3Item, AmplifyS3Exception> = copyShell(source, destination, options)

    /** One HeadObject: size, last modified, ETag, content type, metadata and version ID. */
    suspend fun getProperties(
        path: S3Path,
        options: S3GetPropertiesOptions = S3GetPropertiesOptions.defaults()
    ): Result<S3Item, AmplifyS3Exception> = getPropertiesShell(path, options)

    /**
     * The bucket's unfinished uploadFile, uploadData and downloadFile transfers whose object key is known, this
     * process's and earlier ones', oldest first, plus each finished one whose result no `result()` call returned, with
     * its result ready: one is kept for 7 days after it finished, and the next cleanup of the bucket's store after that
     * removes it, unless its multipart upload's abort is still owed, which a later launch's cleanup sends first. One
     * call hands such a result out, as it returns: a caller cancelled before then leaves it for the
     * next call, but one cancelled after, as under `withContext`, `withTimeout` or `async`, loses it, so call this
     * directly in the coroutine that uses the list. A referenced operation comes back as the same instance; never a
     * downloadData. An earlier process's transfer that [uploadFile] and [downloadFile] say fails after a restart for
     * its age is listed failed; one that fails for its file is listed as it stood, and its operation fails once the
     * file is checked. Past 1,000 finished ones in memory, one whose operation the app let go of waits in the store for
     * a later launch. An earlier launch's upload whose file, or uploadData's staged copy, is missing or no longer the
     * same file fails with [AmplifyS3LocalFileException] before its next PutObject or UploadPart, and before its
     * CompleteMultipartUpload unless, as [uploadFile] says, S3's parts complete it without the file. Fails with
     * [AmplifyS3TransferException] while the bucket's transfer store can't be read, with
     * [AmplifyS3ConfigurationException] where WorkManager isn't initialized, and with [AmplifyS3ValidationException]
     * for a bucket `clientConfiguration.buckets` lacks or whose name or region isn't valid; while another process holds
     * the store, or where a newer version of the client wrote it, lists only this process's transfers. Call it at
     * launch for each bucket the app transfers in. Any client of the bucket lists the transfers a closed client left,
     * whenever it was created, and can resume them. In this process they keep the closed client's credentials; after a
     * process death, a saved one runs with the credentials and configureClient settings of the first open client to
     * start a transfer in the bucket or list its transfers, or made while they ran, else of the first open one made for
     * the bucket, which may be another user's: to keep one user's transfers from the next, cancel them and await each
     * one's `result()` before closing the client, since a finished one no `result()` call returned is listed once by
     * the next client of the bucket. Of a result an earlier launch saved, an error keeps its type, texts, `statusCode`
     * and `s3ErrorCode`, but not its cause.
     */
    suspend fun listTransfers(
        options: S3ListTransfersOptions = S3ListTransfersOptions.defaults()
    ): Result<List<S3Transfer>, AmplifyS3Exception> = listTransfersShell(options)

    /**
     * Detaches the client: every API then fails with [AmplifyS3ConfigurationException] before any other check, while
     * the calls and transfers it started run on with its providers, and a call made as it closes does either; its own
     * SDK clients close once they are done, and [s3Client] stays open. A failed or cancelled multipart upload still
     * sends its AbortMultipartUpload after close(), retries included, signed with this client's credentials, and
     * close() doesn't wait for it. From then on, as once the GC collects an unclosed client, no saved transfer takes
     * its credentials, but one that took them before keeps them. Any client of the bucket, whenever it was created,
     * lists the transfers it left and can resume them, with the credentials [listTransfers] describes: at sign-out,
     * cancel a user's transfers and await each one's `result()` before closing its client. Idempotent, thread-safe,
     * returns at once. Close clients you are done with: until the GC collects it, an unclosed client's credentials can
     * still resume saved transfers, and its SDK clients close only after the transfers that outlive it, or never if
     * none does.
     */
    fun close() = closeShell()
}
