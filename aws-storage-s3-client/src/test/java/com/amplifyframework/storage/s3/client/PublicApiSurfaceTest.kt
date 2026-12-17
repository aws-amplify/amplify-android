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
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.failedOperation
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.File
import java.lang.reflect.Modifier
import java.net.URL
import kotlin.reflect.KFunction0
import kotlin.reflect.KFunction1
import kotlin.reflect.KFunction2
import kotlin.reflect.KFunction3
import kotlin.reflect.KFunction4
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KProperty
import kotlin.reflect.KSuspendFunction1
import kotlin.reflect.KSuspendFunction2
import kotlin.reflect.KSuspendFunction3
import kotlin.reflect.KSuspendFunction4
import kotlin.reflect.KVisibility
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Pins the public surface as Swift's PublicAPISurfaceTests.swift does. Function and property pins are exact: a dropped
 * or added `suspend`, or any change to a parameter, result or property type, nullability included, fails this file's
 * build. The two `fromAmplifyOutputs` overloads and the constructor, an overload of the internal one tests build
 * clients with, can only be referenced with an expected type, so their pins miss a widened parameter or a narrowed
 * result; reflection pins the constructor's parameters exactly. A never-run block names every argument, so a renamed
 * parameter fails it too.
 */
@OptIn(ExperimentalAmplifyApi::class)
class PublicApiSurfaceTest {

    @Test
    fun `every API has its exact signature and effect`() {
        // Given / When: an exact pin for every API, control, provider method and factory; the two loaders and the
        // constructor are overloads, whose references need an expected type, so theirs are typed references
        val fromJson: (String) -> AmplifyS3ClientConfiguration = AmplifyS3ClientConfiguration::fromAmplifyOutputs
        val fromResource: (Context, Int) -> AmplifyS3ClientConfiguration =
            AmplifyS3ClientConfiguration::fromAmplifyOutputs
        val constructor: KFunction4<
            Context,
            AwsCredentialsProvider<AwsCredentials>,
            AmplifyS3ClientConfiguration,
            AmplifyS3ClientOptions,
            AmplifyS3Client
            > = ::AmplifyS3Client
        val pins = listOf<Any>(
            fromJson,
            fromResource,
            constructor,
            pinFunction(AmplifyS3Client::uploadFile).ofType<
                KFunction4<AmplifyS3Client, S3Path, File, S3UploadFileOptions, S3Operation<S3UploadResult>>
                >(),
            pinFunction(AmplifyS3Client::uploadData).ofType<
                KFunction4<AmplifyS3Client, S3Path, ByteArray, S3UploadDataOptions, S3Operation<S3UploadResult>>
                >(),
            pinFunction(AmplifyS3Client::downloadFile).ofType<
                KFunction4<AmplifyS3Client, S3Path, File, S3DownloadFileOptions, S3Operation<S3DownloadResult>>
                >(),
            pinFunction(AmplifyS3Client::downloadData).ofType<
                KFunction3<AmplifyS3Client, S3Path, S3DownloadDataOptions, S3Operation<S3DownloadDataResult>>
                >(),
            pinFunction(AmplifyS3Client::getUrl).ofType<
                KSuspendFunction3<AmplifyS3Client, S3Path, S3GetUrlOptions, Result<S3GetUrlResult, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::list).ofType<
                KSuspendFunction3<AmplifyS3Client, S3Path, S3ListOptions, Result<S3ListResult, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::listAll).ofType<
                KSuspendFunction3<
                    AmplifyS3Client,
                    S3Path,
                    S3ListAllOptions,
                    Result<S3ListAllResult, AmplifyS3Exception>
                    >
                >(),
            pinFunction(AmplifyS3Client::remove).ofType<
                KSuspendFunction3<AmplifyS3Client, S3Path, S3RemoveOptions, Result<S3Item, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::removeMany).ofType<
                KSuspendFunction3<
                    AmplifyS3Client,
                    List<S3Path>,
                    S3RemoveManyOptions,
                    Result<S3RemoveManyResult, AmplifyS3Exception>
                    >
                >(),
            pinFunction(AmplifyS3Client::copy).ofType<
                KSuspendFunction4<AmplifyS3Client, S3Path, S3Path, S3CopyOptions, Result<S3Item, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::getProperties).ofType<
                KSuspendFunction3<AmplifyS3Client, S3Path, S3GetPropertiesOptions, Result<S3Item, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::listTransfers).ofType<
                KSuspendFunction2<AmplifyS3Client, S3ListTransfersOptions, Result<List<S3Transfer>, AmplifyS3Exception>>
                >(),
            pinFunction(AmplifyS3Client::close).ofType<KFunction1<AmplifyS3Client, Unit>>(),
            pinFunction(S3Operation<S3UploadResult>::result).ofType<
                KSuspendFunction1<S3Operation<S3UploadResult>, Result<S3UploadResult, AmplifyS3Exception>>
                >(),
            pinFunction(S3Operation<S3UploadResult>::pause).ofType<KFunction1<S3Operation<S3UploadResult>, Unit>>(),
            pinFunction(S3Operation<S3UploadResult>::resume).ofType<KFunction1<S3Operation<S3UploadResult>, Unit>>(),
            pinFunction(S3Operation<S3UploadResult>::cancel).ofType<KFunction1<S3Operation<S3UploadResult>, Unit>>(),
            pinFunction(IdentityIdProvider::getIdentityId).ofType<KSuspendFunction1<IdentityIdProvider, String>>(),
            pinFunction(S3ClientConfigurationProvider::applyConfiguration).ofType<
                KFunction2<S3ClientConfigurationProvider, S3Client.Config.Builder, Unit>
                >(),
            pinFunction(AmplifyS3ClientConfiguration::toBuilder).ofType<
                KFunction1<AmplifyS3ClientConfiguration, AmplifyS3ClientConfiguration.Builder>
                >(),
            pinFunction(AmplifyS3ClientConfiguration::builder).ofType<
                KFunction2<String, String, AmplifyS3ClientConfiguration.Builder>
                >(),
            pinFunction(S3Path::fromString).ofType<KFunction1<String, S3Path>>(),
            pinFunction(S3Path::fromIdentityId).ofType<KFunction1<(String) -> String, S3Path>>(),
            pinFunction(S3Bucket::fromOutputs).ofType<KFunction1<String, S3Bucket>>(),
            pinFunction(S3Bucket::fromBucketInfo).ofType<KFunction1<S3BucketInfo, S3Bucket>>(),
            pinFunction(S3ServerSideEncryption::awsKms).ofType<KFunction1<String, S3ServerSideEncryption>>(),
            pinFunction(S3ByteRange::closed).ofType<KFunction2<Long, Long, S3ByteRange>>(),
            pinFunction(S3ByteRange::from).ofType<KFunction1<Long, S3ByteRange>>(),
            pinFunction(S3StallTimeout::disabled).ofType<KFunction0<S3StallTimeout>>(),
            pinFunction(S3StallTimeout::seconds).ofType<KFunction1<Long, S3StallTimeout>>(),
            pinFunction(S3SubpathStrategy::include).ofType<KFunction0<S3SubpathStrategy>>(),
            pinFunction(S3SubpathStrategy::exclude).ofType<KFunction1<String, S3SubpathStrategy>>()
        )

        // Then: this file compiled, and no pin was dropped
        pins.size shouldBe 35

        // And: the one public constructor takes exactly these, nullability included, which its typed pin can't check
        val publicConstructors = AmplifyS3Client::class.constructors.filter { it.visibility == KVisibility.PUBLIC }
        publicConstructors.map { constructor ->
            constructor.parameters.map { "${it.name}: ${it.type}" + if (it.isOptional) " = default" else "" }
        } shouldBe listOf(
            listOf(
                "context: android.content.Context",
                "credentialsProvider: com.amplifyframework.foundation.credentials.AwsCredentialsProvider" +
                    "<com.amplifyframework.foundation.credentials.AwsCredentials>",
                "clientConfiguration: com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration",
                "options: com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions = default"
            )
        )
    }

    @Test
    fun `every property has its exact type`() {
        // Given / When: an exact pin for every public property; settable pins the DSL's setters too
        val pins = listOf<Pinned<*>>(
            pin(AmplifyS3Client::s3Client).ofType<S3Client>(),
            pin(AmplifyS3ClientConfiguration::region).ofType<String>(),
            pin(AmplifyS3ClientConfiguration::bucket).ofType<String>(),
            pin(AmplifyS3ClientConfiguration::buckets).ofType<Map<String, S3BucketInfo>>(),
            settable(AmplifyS3ClientConfiguration.Builder::region).ofType<String>(),
            settable(AmplifyS3ClientConfiguration.Builder::bucket).ofType<String>(),
            settable(AmplifyS3ClientConfiguration.Builder::buckets).ofType<Map<String, S3BucketInfo>>(),
            pin(AmplifyS3ClientOptions::identityIdProvider).ofType<IdentityIdProvider?>(),
            pin(AmplifyS3ClientOptions::defaultUrlExpiration).ofType<Duration>(),
            pin(AmplifyS3ClientOptions::useAccelerateEndpoint).ofType<Boolean>(),
            pin(AmplifyS3ClientOptions::multipartUploadThreshold).ofType<Long>(),
            pin(AmplifyS3ClientOptions::multipartUploadPartSize).ofType<Long>(),
            pin(AmplifyS3ClientOptions::progressStallTimeout).ofType<S3StallTimeout>(),
            pin(AmplifyS3ClientOptions::configureClient).ofType<S3ClientConfigurationProvider?>(),
            settable(AmplifyS3ClientOptions.Builder::identityIdProvider).ofType<IdentityIdProvider?>(),
            settable(AmplifyS3ClientOptions.Builder::defaultUrlExpiration).ofType<Duration>(),
            settable(AmplifyS3ClientOptions.Builder::useAccelerateEndpoint).ofType<Boolean>(),
            settable(AmplifyS3ClientOptions.Builder::multipartUploadThreshold).ofType<Long>(),
            settable(AmplifyS3ClientOptions.Builder::multipartUploadPartSize).ofType<Long>(),
            settable(AmplifyS3ClientOptions.Builder::progressStallTimeout).ofType<S3StallTimeout>(),
            // Its setter is private: assigned through configureClient(…) and its DSL overload.
            pin(AmplifyS3ClientOptions.Builder::configureClient).ofType<S3ClientConfigurationProvider?>(),
            pin(S3UploadFileOptions::metadata).ofType<Map<String, String>>(),
            pin(S3UploadFileOptions::bucket).ofType<S3Bucket?>(),
            pin(S3UploadFileOptions::contentType).ofType<String?>(),
            pin(S3UploadFileOptions::useAccelerateEndpoint).ofType<Boolean?>(),
            pin(S3UploadFileOptions::serverSideEncryption).ofType<S3ServerSideEncryption?>(),
            pin(S3UploadFileOptions::progressStallTimeout).ofType<S3StallTimeout?>(),
            settable(S3UploadFileOptions.Builder::metadata).ofType<Map<String, String>>(),
            settable(S3UploadFileOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3UploadFileOptions.Builder::contentType).ofType<String?>(),
            settable(S3UploadFileOptions.Builder::useAccelerateEndpoint).ofType<Boolean?>(),
            settable(S3UploadFileOptions.Builder::serverSideEncryption).ofType<S3ServerSideEncryption?>(),
            settable(S3UploadFileOptions.Builder::progressStallTimeout).ofType<S3StallTimeout?>(),
            pin(S3UploadDataOptions::metadata).ofType<Map<String, String>>(),
            pin(S3UploadDataOptions::bucket).ofType<S3Bucket?>(),
            pin(S3UploadDataOptions::contentType).ofType<String?>(),
            pin(S3UploadDataOptions::useAccelerateEndpoint).ofType<Boolean?>(),
            pin(S3UploadDataOptions::serverSideEncryption).ofType<S3ServerSideEncryption?>(),
            pin(S3UploadDataOptions::progressStallTimeout).ofType<S3StallTimeout?>(),
            settable(S3UploadDataOptions.Builder::metadata).ofType<Map<String, String>>(),
            settable(S3UploadDataOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3UploadDataOptions.Builder::contentType).ofType<String?>(),
            settable(S3UploadDataOptions.Builder::useAccelerateEndpoint).ofType<Boolean?>(),
            settable(S3UploadDataOptions.Builder::serverSideEncryption).ofType<S3ServerSideEncryption?>(),
            settable(S3UploadDataOptions.Builder::progressStallTimeout).ofType<S3StallTimeout?>(),
            pin(S3DownloadFileOptions::bucket).ofType<S3Bucket?>(),
            pin(S3DownloadFileOptions::useAccelerateEndpoint).ofType<Boolean?>(),
            pin(S3DownloadFileOptions::bytesRange).ofType<S3ByteRange?>(),
            settable(S3DownloadFileOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3DownloadFileOptions.Builder::useAccelerateEndpoint).ofType<Boolean?>(),
            settable(S3DownloadFileOptions.Builder::bytesRange).ofType<S3ByteRange?>(),
            pin(S3DownloadDataOptions::bucket).ofType<S3Bucket?>(),
            pin(S3DownloadDataOptions::useAccelerateEndpoint).ofType<Boolean?>(),
            pin(S3DownloadDataOptions::bytesRange).ofType<S3ByteRange?>(),
            settable(S3DownloadDataOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3DownloadDataOptions.Builder::useAccelerateEndpoint).ofType<Boolean?>(),
            settable(S3DownloadDataOptions.Builder::bytesRange).ofType<S3ByteRange?>(),
            pin(S3GetUrlOptions::expires).ofType<Duration?>(),
            pin(S3GetUrlOptions::bucket).ofType<S3Bucket?>(),
            pin(S3GetUrlOptions::method).ofType<S3AccessMethod>(),
            pin(S3GetUrlOptions::validateObjectExistence).ofType<Boolean>(),
            pin(S3GetUrlOptions::useAccelerateEndpoint).ofType<Boolean?>(),
            settable(S3GetUrlOptions.Builder::expires).ofType<Duration?>(),
            settable(S3GetUrlOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3GetUrlOptions.Builder::method).ofType<S3AccessMethod>(),
            settable(S3GetUrlOptions.Builder::validateObjectExistence).ofType<Boolean>(),
            settable(S3GetUrlOptions.Builder::useAccelerateEndpoint).ofType<Boolean?>(),
            pin(S3ListOptions::subpathStrategy).ofType<S3SubpathStrategy>(),
            pin(S3ListOptions::pageSize).ofType<Int>(),
            pin(S3ListOptions::bucket).ofType<S3Bucket?>(),
            pin(S3ListOptions::nextToken).ofType<String?>(),
            settable(S3ListOptions.Builder::subpathStrategy).ofType<S3SubpathStrategy>(),
            settable(S3ListOptions.Builder::pageSize).ofType<Int>(),
            settable(S3ListOptions.Builder::bucket).ofType<S3Bucket?>(),
            settable(S3ListOptions.Builder::nextToken).ofType<String?>(),
            pin(S3ListAllOptions::subpathStrategy).ofType<S3SubpathStrategy>(),
            pin(S3ListAllOptions::bucket).ofType<S3Bucket?>(),
            settable(S3ListAllOptions.Builder::subpathStrategy).ofType<S3SubpathStrategy>(),
            settable(S3ListAllOptions.Builder::bucket).ofType<S3Bucket?>(),
            pin(S3RemoveOptions::bucket).ofType<S3Bucket?>(),
            settable(S3RemoveOptions.Builder::bucket).ofType<S3Bucket?>(),
            pin(S3RemoveManyOptions::bucket).ofType<S3Bucket?>(),
            settable(S3RemoveManyOptions.Builder::bucket).ofType<S3Bucket?>(),
            pin(S3GetPropertiesOptions::bucket).ofType<S3Bucket?>(),
            settable(S3GetPropertiesOptions.Builder::bucket).ofType<S3Bucket?>(),
            pin(S3ListTransfersOptions::bucket).ofType<S3Bucket?>(),
            settable(S3ListTransfersOptions.Builder::bucket).ofType<S3Bucket?>(),
            pin(S3CopyOptions::sourceBucket).ofType<S3Bucket?>(),
            pin(S3CopyOptions::destinationBucket).ofType<S3Bucket?>(),
            settable(S3CopyOptions.Builder::sourceBucket).ofType<S3Bucket?>(),
            settable(S3CopyOptions.Builder::destinationBucket).ofType<S3Bucket?>(),
            pin(S3BucketInfo::bucketName).ofType<String>(),
            pin(S3BucketInfo::region).ofType<String>(),
            pin(S3ServerSideEncryption.Companion::AES256).ofType<S3ServerSideEncryption>(),
            pin(S3ServerSideEncryption.Companion::AWS_KMS).ofType<S3ServerSideEncryption>(),
            pin(S3ByteRange.Closed::first).ofType<Long>(),
            pin(S3ByteRange.Closed::last).ofType<Long>(),
            pin(S3ByteRange.From::first).ofType<Long>(),
            pin(S3StallTimeout.Interval::duration).ofType<Duration>(),
            pin(S3SubpathStrategy.Exclude::delimiter).ofType<String>(),
            pin(S3Item::path).ofType<String>(),
            pin(S3Item::size).ofType<Long?>(),
            pin(S3Item::lastModified).ofType<Instant?>(),
            pin(S3Item::eTag).ofType<String?>(),
            pin(S3Item::contentType).ofType<String?>(),
            pin(S3Item::metadata).ofType<Map<String, String>>(),
            pin(S3Item::versionId).ofType<String?>(),
            pin(S3UploadResult::item).ofType<S3Item>(),
            pin(S3DownloadResult::item).ofType<S3Item>(),
            pin(S3DownloadResult::localFile).ofType<File>(),
            pin(S3DownloadDataResult::item).ofType<S3Item>(),
            pin(S3DownloadDataResult::data).ofType<ByteArray>(),
            pin(S3GetUrlResult::url).ofType<URL>(),
            pin(S3GetUrlResult::expiresAt).ofType<Instant>(),
            pin(S3ListResult::items).ofType<List<S3Item>>(),
            pin(S3ListResult::excludedSubpaths).ofType<List<String>>(),
            pin(S3ListResult::nextToken).ofType<String?>(),
            pin(S3ListResult::hasNextPage).ofType<Boolean>(),
            pin(S3ListAllResult::items).ofType<List<S3Item>>(),
            pin(S3ListAllResult::excludedSubpaths).ofType<List<String>>(),
            pin(S3RemoveManyResult::removedItems).ofType<List<S3Item>>(),
            pin(S3RemoveManyResult::failures).ofType<List<S3RemoveManyResult.Failure>>(),
            pin(S3RemoveManyResult::unsentPaths).ofType<List<String>>(),
            pin(S3RemoveManyResult.Failure::path).ofType<String>(),
            pin(S3RemoveManyResult.Failure::code).ofType<String?>(),
            pin(S3RemoveManyResult.Failure::message).ofType<String?>(),
            pin(S3RemoveManyResult.Failure::versionId).ofType<String?>(),
            pin(S3TransferProgress::transferredBytes).ofType<Long>(),
            pin(S3TransferProgress::totalBytes).ofType<Long?>(),
            pin(S3TransferProgress::state).ofType<S3TransferState>(),
            pin(S3TransferProgress::fractionCompleted).ofType<Double?>(),
            pin(S3Operation<S3UploadResult>::transferId).ofType<String>(),
            pin(S3Operation<S3UploadResult>::progress).ofType<Flow<S3TransferProgress>>(),
            pin(S3Operation<S3UploadResult>::state).ofType<S3TransferState>(),
            pin(S3Transfer::kind).ofType<S3Transfer.Kind>(),
            pin(S3Transfer::path).ofType<String>(),
            pin(S3Transfer::bucket).ofType<S3BucketInfo>(),
            pin(S3Transfer::localFile).ofType<File?>(),
            pin(S3Transfer::createdAt).ofType<Instant>(),
            pin(S3Transfer::transferId).ofType<String>(),
            pin(S3Transfer.Kind.Upload::operation).ofType<S3Operation<S3UploadResult>>(),
            pin(S3Transfer.Kind.Download::operation).ofType<S3Operation<S3DownloadResult>>(),
            pin(AmplifyS3Exception::statusCode).ofType<Int?>(),
            pin(AmplifyS3Exception::s3ErrorCode).ofType<String?>(),
            pin(AmplifyS3AccessDeniedException::statusCode).ofType<Int?>(),
            pin(AmplifyS3AccessDeniedException::s3ErrorCode).ofType<String?>(),
            pin(AmplifyS3NotFoundException::statusCode).ofType<Int?>(),
            pin(AmplifyS3NotFoundException::s3ErrorCode).ofType<String?>(),
            pin(AmplifyS3ServiceException::statusCode).ofType<Int?>(),
            pin(AmplifyS3ServiceException::s3ErrorCode).ofType<String?>()
        )

        // Then: this file compiled, and no pin was dropped
        pins.size shouldBe 150
    }

    @Test
    fun `the defaults are the documented ones`() {
        // Given: every options type's defaults()
        val client = AmplifyS3ClientOptions.defaults()
        val uploadFile = S3UploadFileOptions.defaults()
        val uploadData = S3UploadDataOptions.defaults()
        val downloadFile = S3DownloadFileOptions.defaults()
        val downloadData = S3DownloadDataOptions.defaults()
        val getUrl = S3GetUrlOptions.defaults()
        val list = S3ListOptions.defaults()
        val listAll = S3ListAllOptions.defaults()
        val remove = S3RemoveOptions.defaults()
        val removeMany = S3RemoveManyOptions.defaults()
        val getProperties = S3GetPropertiesOptions.defaults()
        val listTransfers = S3ListTransfersOptions.defaults()
        val copy = S3CopyOptions.defaults()

        // Then: each field holds Swift's default, as its PublicAPISurfaceTests.testDefaults checks
        client.identityIdProvider shouldBe null
        client.defaultUrlExpiration shouldBe 15.minutes
        client.useAccelerateEndpoint shouldBe false
        client.multipartUploadThreshold shouldBe 5_242_880L
        client.multipartUploadPartSize shouldBe 5_242_880L
        client.progressStallTimeout shouldBe S3StallTimeout.Disabled
        client.configureClient shouldBe null
        uploadFile.metadata shouldBe emptyMap()
        uploadFile.bucket shouldBe null
        uploadFile.contentType shouldBe null
        uploadFile.useAccelerateEndpoint shouldBe null
        uploadFile.serverSideEncryption shouldBe null
        uploadFile.progressStallTimeout shouldBe null
        uploadData.metadata shouldBe emptyMap()
        uploadData.bucket shouldBe null
        uploadData.contentType shouldBe null
        uploadData.useAccelerateEndpoint shouldBe null
        uploadData.serverSideEncryption shouldBe null
        uploadData.progressStallTimeout shouldBe null
        downloadFile.bucket shouldBe null
        downloadFile.useAccelerateEndpoint shouldBe null
        downloadFile.bytesRange shouldBe null
        downloadData.bucket shouldBe null
        downloadData.useAccelerateEndpoint shouldBe null
        downloadData.bytesRange shouldBe null
        getUrl.expires shouldBe null
        getUrl.bucket shouldBe null
        getUrl.method shouldBe S3AccessMethod.GET
        getUrl.validateObjectExistence shouldBe false
        getUrl.useAccelerateEndpoint shouldBe null
        list.subpathStrategy shouldBe S3SubpathStrategy.Include
        list.pageSize shouldBe 1_000
        list.bucket shouldBe null
        list.nextToken shouldBe null
        listAll.subpathStrategy shouldBe S3SubpathStrategy.Include
        listAll.bucket shouldBe null
        remove.bucket shouldBe null
        removeMany.bucket shouldBe null
        getProperties.bucket shouldBe null
        listTransfers.bucket shouldBe null
        copy.sourceBucket shouldBe null
        copy.destinationBucket shouldBe null

        // And: the constructors' and factories' defaults
        AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket").buckets shouldBe emptyMap()
        AmplifyS3ClientConfiguration.builder("us-east-1", "my-app-bucket").build() shouldBe
            AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket")
        S3Item("public/a.jpg") shouldBe S3Item("public/a.jpg", null, null, null, null, emptyMap(), null)
        S3RemoveManyResult(emptyList(), emptyList()).unsentPaths shouldBe emptyList()
        S3SubpathStrategy.Exclude().delimiter shouldBe "/"
        S3SubpathStrategy.exclude() shouldBe S3SubpathStrategy.Exclude("/")

        // And: defaults(), builder().build() and an empty DSL block agree, and each Java setter equals its Kotlin form
        AmplifyS3ClientOptions.builder().build() shouldBe client
        AmplifyS3ClientOptions { } shouldBe client
        S3UploadFileOptions { } shouldBe uploadFile
        S3UploadDataOptions { } shouldBe uploadData
        S3DownloadFileOptions { } shouldBe downloadFile
        S3DownloadDataOptions { } shouldBe downloadData
        S3GetUrlOptions { } shouldBe getUrl
        S3ListOptions { } shouldBe list
        S3ListAllOptions { } shouldBe listAll
        S3RemoveOptions { } shouldBe remove
        S3RemoveManyOptions { } shouldBe removeMany
        S3GetPropertiesOptions { } shouldBe getProperties
        S3ListTransfersOptions { } shouldBe listTransfers
        S3CopyOptions { } shouldBe copy
        AmplifyS3ClientOptions { defaultUrlExpiration = 30.minutes } shouldBe
            AmplifyS3ClientOptions.builder().defaultUrlExpirationSeconds(1_800).build()
        S3GetUrlOptions { expires = 60.seconds } shouldBe S3GetUrlOptions.builder().expiresSeconds(60).build()
        S3StallTimeout.seconds(30) shouldBe S3StallTimeout.Interval(30.seconds)
        S3StallTimeout.disabled() shouldBe S3StallTimeout.Disabled
        S3ByteRange.from(5) shouldBe S3ByteRange.From(5)
        S3ByteRange.closed(0, 9) shouldBe S3ByteRange.Closed(0, 9)
    }

    @Test
    fun `builders keep what they were given`() {
        // Given: a configuration with a distinct value in each field, the caller's own mutable maps, and an SDK builder
        val info = S3BucketInfo("photos-bucket", "us-west-2")
        val configuration = AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket", mapOf("photos" to info))
        val callerBuckets = mutableMapOf("photos" to info)
        val callerMetadata = mutableMapOf("name" to "a.jpg")
        val sdk = S3Client.Config.Builder()

        // When: values are built, then the caller changes its maps, and the DSL's SDK block is applied
        val built = AmplifyS3ClientConfiguration.builder("us-east-1", "my-app-bucket").buckets(callerBuckets).build()
        val uploadFile = S3UploadFileOptions { metadata = callerMetadata }
        val uploadData = S3UploadDataOptions.builder().metadata(callerMetadata).build()
        callerBuckets.clear()
        callerMetadata["name"] = "b.jpg"
        AmplifyS3ClientOptions { configureClient { forcePathStyle = true } }.configureClient.shouldNotBeNull()
            .applyConfiguration(sdk)

        // Then: toBuilder keeps each field in its place, built values hold their own maps, and the DSL block ran
        configuration.toBuilder().build() shouldBe configuration
        built.buckets shouldBe mapOf("photos" to info)
        uploadFile.metadata shouldBe mapOf("name" to "a.jpg")
        uploadData.metadata shouldBe mapOf("name" to "a.jpg")
        sdk.forcePathStyle shouldBe true
    }

    @Test
    fun `value types compare by value`() {
        // Given
        val info = S3BucketInfo("b", "us-east-1")
        val item = S3Item("public/a.jpg")
        val url = "https://my-app-bucket.s3.us-east-1.amazonaws.com/public/a.jpg?X-Amz-Signature=abc"
        val expiresAt = Instant.fromEpochSeconds(60)

        // When / Then
        S3Bucket.fromBucketInfo(info) shouldBe S3Bucket.fromBucketInfo(S3BucketInfo("b", "us-east-1"))
        S3Bucket.fromOutputs("b") shouldNotBe S3Bucket.fromBucketInfo(info)
        S3ServerSideEncryption.awsKms("k") shouldBe S3ServerSideEncryption.awsKms("k")
        S3ServerSideEncryption.AWS_KMS shouldNotBe S3ServerSideEncryption.awsKms("k")
        S3DownloadDataResult(item, byteArrayOf(1, 2)) shouldBe S3DownloadDataResult(item, byteArrayOf(1, 2))
        S3DownloadDataResult(item, byteArrayOf(1, 2)).hashCode() shouldBe
            S3DownloadDataResult(item, byteArrayOf(1, 2)).hashCode()
        S3DownloadDataResult(item, byteArrayOf(1, 2)) shouldNotBe S3DownloadDataResult(item, byteArrayOf(1, 3))
        S3GetUrlResult(URL(url), expiresAt) shouldBe S3GetUrlResult(URL(url), expiresAt)
        S3GetUrlResult(URL(url), expiresAt).hashCode() shouldBe S3GetUrlResult(URL(url), expiresAt).hashCode()
        S3GetUrlResult(URL(url), expiresAt) shouldNotBe S3GetUrlResult(URL(url.replace("a.jpg", "b.jpg")), expiresAt)
        S3GetUrlResult(URL(url), expiresAt) shouldNotBe S3GetUrlResult(URL(url), Instant.fromEpochSeconds(61))
        // By text: hosts that differ only in case are different here, though URL.equals calls them equal
        S3GetUrlResult(URL(url), expiresAt) shouldNotBe S3GetUrlResult(URL(url.replace("my-app", "My-App")), expiresAt)
        S3TransferProgress(1, 2, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe 0.5
        S3TransferProgress(3, 2, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe 1.0
        S3TransferProgress(1, 0, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe null
        S3TransferProgress(1, null, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe null
        S3ListResult(listOf(item), emptyList(), "t").hasNextPage shouldBe true
        S3ListResult(listOf(item), emptyList(), null).hasNextPage shouldBe false
    }

    @Test
    fun `a transfer's fraction is 1 once it completes, and before that none without a positive total, clamped to 1`() {
        // Given / When / Then: Swift's testFractionCompleted vectors, a completed empty upload's among them
        S3TransferProgress(10, null, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe null
        S3TransferProgress(10, 0, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe null
        S3TransferProgress(0, 0, S3TransferState.FAILED).fractionCompleted shouldBe null
        S3TransferProgress(25, 100, S3TransferState.IN_PROGRESS).fractionCompleted shouldBe 0.25
        S3TransferProgress(150, 100, S3TransferState.COMPLETED).fractionCompleted shouldBe 1.0
        S3TransferProgress(0, 0, S3TransferState.COMPLETED).fractionCompleted shouldBe 1.0
        S3TransferProgress(0, null, S3TransferState.COMPLETED).fractionCompleted shouldBe 1.0
        S3TransferProgress(50, 100, S3TransferState.COMPLETED).fractionCompleted shouldBe 1.0
    }

    @Test
    fun `toString never prints the cause of an error or a presigned URL`() {
        // Given: a cause whose message names an object key, as S3's AccessDenied message does
        val cause = IllegalStateException("Not authorized on arn:aws:s3:::my-app-bucket/private/photo.jpg")
        val accessDenied =
            AmplifyS3AccessDeniedException("S3 denied access.", "Check the policy.", cause, 403, "AccessDenied")
        val errors = listOf(
            accessDenied,
            AmplifyS3CredentialsException("m", "r", cause),
            AmplifyS3NotFoundException("m", "r", cause, 404, "NoSuchKey"),
            AmplifyS3ServiceException("m", "r", cause, 503, "SlowDown"),
            AmplifyS3ValidationException("m", "r", cause),
            AmplifyS3LocalFileException("m", "r", cause),
            AmplifyS3TransferException("m", "r", cause),
            AmplifyS3CancelledException("m", "r", cause),
            AmplifyS3ConfigurationException("m", "r", cause),
            AmplifyS3UnknownException("m", "r", cause)
        )
        val expiresAt = Instant.fromEpochSeconds(60)
        val url = URL("https://my-app-bucket.s3.us-east-1.amazonaws.com/private/photo.jpg?X-Amz-Signature=abc")

        // When / Then: the class, texts, status and code, never the cause; a URL result shows only its expiry
        accessDenied.toString() shouldBe "AmplifyS3AccessDeniedException(message=S3 denied access., statusCode=403, " +
            "s3ErrorCode=AccessDenied, recoverySuggestion=Check the policy.)"
        AmplifyS3ValidationException("The path is empty.", "Pass a key.").toString() shouldBe
            "AmplifyS3ValidationException(message=The path is empty., statusCode=null, s3ErrorCode=null, " +
            "recoverySuggestion=Pass a key.)"
        errors.forEach { error ->
            error.toString() shouldStartWith "${error::class.simpleName}(message="
            error.toString() shouldNotContain "photo.jpg"
            error.toString() shouldNotContain "IllegalStateException"
        }
        S3GetUrlResult(url, expiresAt).toString() shouldBe "S3GetUrlResult(expiresAt=$expiresAt)"

        // And: toString is final, so no later subtype, a data class included, can print its cause
        Modifier.isFinal(AmplifyS3Exception::class.java.getMethod("toString").modifiers) shouldBe true
    }

    @Test
    fun `an already-failed operation fails at once and its progress ends`() = runTest(timeout = 10.seconds) {
        // Given: the failed handle every PR 01 transfer API returns
        val error = AmplifyS3ConfigurationException("This AmplifyS3Client is closed.", "Create a new client.")
        val operation = failedOperation<S3UploadResult>(error, totalBytes = 3)

        // When / Then: one FAILED snapshot, the result at once, and no-op controls
        operation.result() shouldBeFailure error
        operation.progress.toList() shouldBe listOf(S3TransferProgress(0, 3, S3TransferState.FAILED))
        operation.state shouldBe S3TransferState.FAILED
        operation.pause()
        operation.resume()
        operation.cancel()
        operation.state shouldBe S3TransferState.FAILED
    }

    // Never run: each API called with only its required arguments, so a new required parameter fails the build.
    @Suppress("unused")
    private suspend fun requiredArgumentsOnly(client: AmplifyS3Client, context: Context) {
        val path = S3Path.fromString("public/photo.jpg")
        val local = File("/tmp/photo.jpg")
        client.uploadFile(path, local)
        client.uploadData(path, byteArrayOf())
        client.downloadFile(path, local)
        client.downloadData(path).transferId
        client.getUrl(path)
        client.list(path)
        client.listAll(path)
        client.remove(path)
        client.removeMany(listOf(path))
        client.copy(path, path)
        client.getProperties(path)
        client.listTransfers()
        client.close()
        AmplifyS3Client(
            context,
            { AwsCredentials.Static("AKIDEXAMPLE", "secret") },
            AmplifyS3ClientConfiguration(region = "us-east-1", bucket = "my-app-bucket")
        )
    }

    // Never run: every API, constructor and factory with every argument named, options included, so renaming a
    // parameter fails the build, as a changed argument label fails Swift's (any Kotlin caller may name arguments).
    @Suppress("unused")
    private suspend fun everyArgumentNamed(client: AmplifyS3Client, context: Context, sdk: S3Client.Config.Builder) {
        val path = S3Path.fromString(path = "public/photo.jpg")
        val identityPath = S3Path.fromIdentityId(resolver = { identityId -> "private/$identityId/photo.jpg" })
        val local = File("/tmp/photo.jpg")
        val info = S3BucketInfo(bucketName = "photos-bucket", region = "us-west-2")
        val configuration = AmplifyS3ClientConfiguration(
            region = "us-east-1",
            bucket = "my-app-bucket",
            buckets = mapOf("photos" to info)
        )
        AmplifyS3ClientConfiguration.builder(region = "us-east-1", bucket = "my-app-bucket").build()
        AmplifyS3ClientConfiguration.fromAmplifyOutputs(json = "{}")
        AmplifyS3ClientConfiguration.fromAmplifyOutputs(context = context, resourceId = 1)
        AmplifyS3Client(
            context = context,
            credentialsProvider = { AwsCredentials.Static("AKIDEXAMPLE", "secret") },
            clientConfiguration = configuration,
            options = AmplifyS3ClientOptions.builder().defaultUrlExpirationSeconds(seconds = 900).build()
        )
        S3ClientConfigurationProvider { it.forcePathStyle = true }.applyConfiguration(builder = sdk)
        val upload = client.uploadFile(path = path, local = local, options = S3UploadFileOptions.defaults())
        client.uploadData(path = path, data = byteArrayOf(), options = S3UploadDataOptions.defaults())
        val download = client.downloadFile(path = path, local = local, options = S3DownloadFileOptions.defaults())
        client.downloadData(path = path, options = S3DownloadDataOptions.defaults()).transferId
        client.getUrl(path = path, options = S3GetUrlOptions.builder().expiresSeconds(seconds = 60).build())
        client.list(path = path, options = S3ListOptions.defaults())
        client.listAll(path = path, options = S3ListAllOptions.defaults())
        client.remove(path = path, options = S3RemoveOptions.defaults())
        client.removeMany(paths = listOf(path, identityPath), options = S3RemoveManyOptions.defaults())
        client.copy(source = path, destination = identityPath, options = S3CopyOptions.defaults())
        client.getProperties(path = path, options = S3GetPropertiesOptions.defaults())
        client.listTransfers(options = S3ListTransfersOptions.defaults())
        S3Transfer.Kind.Upload(operation = upload)
        S3Transfer.Kind.Download(operation = download)
        S3Bucket.fromOutputs(name = "photos")
        S3Bucket.fromBucketInfo(bucketInfo = info)
        S3ServerSideEncryption.awsKms(keyId = "key-id")
        S3ByteRange.closed(first = 0, last = 1)
        S3ByteRange.from(first = 0)
        S3ByteRange.Closed(first = 0, last = 1)
        S3ByteRange.From(first = 0)
        S3StallTimeout.seconds(seconds = 30)
        S3StallTimeout.Interval(duration = 30.seconds)
        S3SubpathStrategy.exclude(delimiter = "/")
        S3SubpathStrategy.Exclude(delimiter = "/")
        val item = S3Item(
            path = "public/photo.jpg",
            size = null,
            lastModified = null,
            eTag = null,
            contentType = null,
            metadata = emptyMap(),
            versionId = null
        )
        S3UploadResult(item = item)
        S3DownloadResult(item = item, localFile = local)
        S3DownloadDataResult(item = item, data = byteArrayOf())
        S3GetUrlResult(url = URL("https://my-app-bucket.s3.amazonaws.com/a"), expiresAt = Instant.fromEpochSeconds(0))
        S3ListResult(items = listOf(item), excludedSubpaths = emptyList(), nextToken = null)
        S3ListAllResult(items = listOf(item), excludedSubpaths = emptyList())
        S3RemoveManyResult(
            removedItems = listOf(item),
            failures = listOf(S3RemoveManyResult.Failure(path = "a", code = null, message = null, versionId = null)),
            unsentPaths = emptyList()
        )
        S3TransferProgress(transferredBytes = 0, totalBytes = null, state = S3TransferState.WAITING)
        AmplifyS3AccessDeniedException(
            message = "m",
            recoverySuggestion = "r",
            cause = null,
            statusCode = 403,
            s3ErrorCode = "AccessDenied"
        )
        AmplifyS3CredentialsException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3NotFoundException(
            message = "m",
            recoverySuggestion = "r",
            cause = null,
            statusCode = 404,
            s3ErrorCode = "NoSuchKey"
        )
        AmplifyS3ServiceException(
            message = "m",
            recoverySuggestion = "r",
            cause = null,
            statusCode = 503,
            s3ErrorCode = "SlowDown"
        )
        AmplifyS3ValidationException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3LocalFileException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3TransferException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3CancelledException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3ConfigurationException(message = "m", recoverySuggestion = "r", cause = null)
        AmplifyS3UnknownException(message = "m", recoverySuggestion = "r", cause = null)
    }

    // Exhaustive on purpose: a new value fails this file's build, so additions are deliberate.
    @Suppress("unused")
    private fun everyState(state: S3TransferState) = when (state) {
        S3TransferState.WAITING, S3TransferState.IN_PROGRESS, S3TransferState.PAUSED -> false
        S3TransferState.COMPLETED, S3TransferState.FAILED, S3TransferState.CANCELLED -> true
    }

    @Suppress("unused")
    private fun everyMethod(method: S3AccessMethod) = when (method) {
        S3AccessMethod.GET -> 1
        S3AccessMethod.PUT -> 2
    }

    @Suppress("unused")
    private fun everyStrategy(strategy: S3SubpathStrategy) = when (strategy) {
        S3SubpathStrategy.Include -> null
        is S3SubpathStrategy.Exclude -> strategy.delimiter
    }

    @Suppress("unused")
    private fun everyRange(range: S3ByteRange) = when (range) {
        is S3ByteRange.Closed -> range.last
        is S3ByteRange.From -> null
    }

    @Suppress("unused")
    private fun everyStall(stall: S3StallTimeout) = when (stall) {
        S3StallTimeout.Disabled -> null
        is S3StallTimeout.Interval -> stall.duration
    }

    @Suppress("unused")
    private fun everyKind(kind: S3Transfer.Kind) = when (kind) {
        is S3Transfer.Kind.Upload -> kind.operation.transferId
        is S3Transfer.Kind.Download -> kind.operation.transferId
    }

    @Suppress("unused")
    private fun everyError(error: AmplifyS3Exception) = when (error) {
        is AmplifyS3AccessDeniedException -> 1
        is AmplifyS3CredentialsException -> 2
        is AmplifyS3NotFoundException -> 3
        is AmplifyS3ServiceException -> 4
        is AmplifyS3ValidationException -> 5
        is AmplifyS3LocalFileException -> 6
        is AmplifyS3TransferException -> 7
        is AmplifyS3CancelledException -> 8
        is AmplifyS3ConfigurationException -> 9
        is AmplifyS3UnknownException -> 10
    }

    // A typed KProperty1 alone accepts a narrowed type (String? to String), since its value type is covariant: pin
    // fixes V to the declared type, and ofType then compares it invariantly. settable also needs a public setter.
    private class Pinned<V>(val property: KProperty<V>)

    private fun <V> pin(property: KProperty<V>) = Pinned(property)

    private fun <V> settable(property: KMutableProperty1<*, V>) = Pinned(property)

    private fun <V> Pinned<V>.ofType() = this

    // A typed KFunctionN alone accepts a widened parameter (File to File?) and a narrowed result, since its parameters
    // are contravariant and its result covariant: pinFunction fixes F to the reference's own type, and ofType then
    // compares it invariantly.
    private class PinnedFunction<F>(val function: F)

    private fun <F> pinFunction(function: F) = PinnedFunction(function)

    private fun <F> PinnedFunction<F>.ofType() = this
}
