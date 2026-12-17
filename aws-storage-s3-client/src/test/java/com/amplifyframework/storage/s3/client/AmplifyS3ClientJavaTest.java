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

package com.amplifyframework.storage.s3.client;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;

import com.amplifyframework.foundation.credentials.AwsCredentials;
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider;

import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import aws.sdk.kotlin.services.s3.S3Client;
import kotlin.coroutines.Continuation;
import kotlin.time.Instant;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Everything a Java app, or the Java V2 plugin, builds and calls without Kotlin. Compiled with -Xlint:all -Werror,
 * as every Java source in the repo is. The suspend APIs, {@code result()} and {@code progress} need Kotlin.
 */
public class AmplifyS3ClientJavaTest {
    private static final long MIB = 1024L * 1024L;

    private final AwsCredentialsProvider<AwsCredentials> credentials =
        (Continuation<? super AwsCredentials> continuation) -> new AwsCredentials.Static("AKIDEXAMPLE", "secret");

    // AGP's unit-test android.jar keeps constructors, so this is a Context a refused constructor never touches.
    private final Context context = new ContextWrapper(null);

    /** The configuration builds through its constructors and both builders, and compares by value. */
    @Test
    public void configurationBuildsThroughConstructorsAndBuilders() {
        AmplifyS3ClientConfiguration plain = new AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket");
        AmplifyS3ClientConfiguration built = AmplifyS3ClientConfiguration.builder("us-east-1", "my-app-bucket")
            .buckets(Collections.singletonMap("photos", new S3BucketInfo("photos-bucket", "us-west-2")))
            .build();
        AmplifyS3ClientConfiguration edited = built.toBuilder().bucket("other-bucket").region("eu-west-1").build();

        assertEquals(Collections.emptyMap(), plain.getBuckets());
        assertEquals("us-west-2", built.getBuckets().get("photos").getRegion());
        assertEquals("photos-bucket", built.getBuckets().get("photos").getBucketName());
        assertEquals("other-bucket", edited.getBucket());
        assertEquals("eu-west-1", edited.getRegion());
        assertEquals(built.getBuckets(), edited.getBuckets());
        assertEquals(plain, AmplifyS3ClientConfiguration.builder("us-east-1", "my-app-bucket").build());
    }

    /** Client options build through the Java builder, Duration setters and SDK hook included. */
    @Test
    public void clientOptionsBuildThroughTheBuilder() {
        IdentityIdProvider identity = (Continuation<? super String> continuation) -> "us-east-1:identity";
        AmplifyS3ClientOptions options = AmplifyS3ClientOptions.builder()
            .identityIdProvider(identity)
            .defaultUrlExpirationSeconds(604_800)
            .useAccelerateEndpoint(true)
            .multipartUploadThreshold(10 * MIB)
            .multipartUploadPartSize(8 * MIB)
            .progressStallTimeout(S3StallTimeout.seconds(60))
            .configureClient(builder -> builder.setForcePathStyle(true))
            .build();
        S3Client.Config.Builder sdkBuilder = new S3Client.Config.Builder();
        options.getConfigureClient().applyConfiguration(sdkBuilder);

        assertSame(identity, options.getIdentityIdProvider());
        assertTrue(options.getUseAccelerateEndpoint());
        assertEquals(10 * MIB, options.getMultipartUploadThreshold());
        assertEquals(8 * MIB, options.getMultipartUploadPartSize());
        assertEquals(S3StallTimeout.seconds(60), options.getProgressStallTimeout());
        assertEquals(Boolean.TRUE, sdkBuilder.getForcePathStyle());
        assertEquals(AmplifyS3ClientOptions.defaults(), AmplifyS3ClientOptions.builder().build());
        assertNotEquals(
            AmplifyS3ClientOptions.defaults(),
            AmplifyS3ClientOptions.builder().defaultUrlExpirationSeconds(60).build()
        );
        assertEquals(5 * MIB, AmplifyS3ClientOptions.defaults().getMultipartUploadThreshold());
        assertSame(S3StallTimeout.Disabled.INSTANCE, AmplifyS3ClientOptions.defaults().getProgressStallTimeout());
        assertNull(AmplifyS3ClientOptions.builder().configureClient(null).build().getConfigureClient());
    }

    /** Every per-operation options type builds through its Java builder, which keeps each value set. */
    @Test
    public void perOperationOptionsBuildThroughTheirBuilders() {
        S3Bucket bucket = S3Bucket.fromBucketInfo(new S3BucketInfo("b", "us-east-1"));
        S3Bucket named = S3Bucket.fromOutputs("photos");
        S3UploadFileOptions uploadFile = S3UploadFileOptions.builder()
            .metadata(Collections.singletonMap("k", "v"))
            .bucket(bucket)
            .contentType("image/jpeg")
            .useAccelerateEndpoint(false)
            .serverSideEncryption(S3ServerSideEncryption.awsKms("key-id"))
            .progressStallTimeout(S3StallTimeout.disabled())
            .build();
        S3UploadDataOptions uploadData = S3UploadDataOptions.builder()
            .metadata(Collections.singletonMap("k", "w"))
            .bucket(named)
            .contentType("text/plain")
            .useAccelerateEndpoint(true)
            .serverSideEncryption(S3ServerSideEncryption.AES256)
            .progressStallTimeout(S3StallTimeout.seconds(30))
            .build();
        S3UploadDataOptions cleared = S3UploadDataOptions.builder()
            .bucket(named)
            .bucket(null)
            .contentType("text/plain")
            .contentType(null)
            .useAccelerateEndpoint(true)
            .useAccelerateEndpoint(null)
            .serverSideEncryption(S3ServerSideEncryption.AES256)
            .serverSideEncryption(null)
            .progressStallTimeout(S3StallTimeout.seconds(30))
            .progressStallTimeout(null)
            .build();
        S3DownloadFileOptions downloadFile = S3DownloadFileOptions.builder()
            .bucket(bucket)
            .useAccelerateEndpoint(true)
            .bytesRange(S3ByteRange.from(100))
            .build();
        S3DownloadDataOptions downloadData = S3DownloadDataOptions.builder()
            .bucket(named)
            .useAccelerateEndpoint(false)
            .bytesRange(S3ByteRange.closed(0, 1_023))
            .build();
        S3GetUrlOptions getUrl = S3GetUrlOptions.builder()
            .expiresSeconds(60)
            .bucket(bucket)
            .method(S3AccessMethod.PUT)
            .validateObjectExistence(true)
            .useAccelerateEndpoint(false)
            .build();
        S3ListOptions list = S3ListOptions.builder()
            .subpathStrategy(S3SubpathStrategy.exclude())
            .pageSize(100)
            .bucket(bucket)
            .nextToken("token")
            .build();
        S3ListAllOptions listAll = S3ListAllOptions.builder()
            .subpathStrategy(S3SubpathStrategy.exclude("|"))
            .bucket(named)
            .build();
        S3CopyOptions copy = S3CopyOptions.builder().sourceBucket(bucket).destinationBucket(named).build();

        assertEquals(Collections.singletonMap("k", "v"), uploadFile.getMetadata());
        assertEquals(bucket, uploadFile.getBucket());
        assertEquals("image/jpeg", uploadFile.getContentType());
        assertEquals(Boolean.FALSE, uploadFile.getUseAccelerateEndpoint());
        assertEquals(S3ServerSideEncryption.awsKms("key-id"), uploadFile.getServerSideEncryption());
        assertSame(S3StallTimeout.Disabled.INSTANCE, uploadFile.getProgressStallTimeout());
        assertEquals(Collections.singletonMap("k", "w"), uploadData.getMetadata());
        assertEquals(named, uploadData.getBucket());
        assertEquals("text/plain", uploadData.getContentType());
        assertEquals(Boolean.TRUE, uploadData.getUseAccelerateEndpoint());
        assertSame(S3ServerSideEncryption.AES256, uploadData.getServerSideEncryption());
        assertEquals(S3StallTimeout.seconds(30), uploadData.getProgressStallTimeout());
        assertEquals(S3UploadDataOptions.defaults(), cleared);
        assertEquals(bucket, downloadFile.getBucket());
        assertEquals(Boolean.TRUE, downloadFile.getUseAccelerateEndpoint());
        assertEquals(S3ByteRange.from(100), downloadFile.getBytesRange());
        assertEquals(named, downloadData.getBucket());
        assertEquals(Boolean.FALSE, downloadData.getUseAccelerateEndpoint());
        assertEquals(1_023L, ((S3ByteRange.Closed) downloadData.getBytesRange()).getLast());
        assertNotEquals(S3GetUrlOptions.defaults(), S3GetUrlOptions.builder().expiresSeconds(60).build());
        assertEquals(bucket, getUrl.getBucket());
        assertEquals(S3AccessMethod.PUT, getUrl.getMethod());
        assertTrue(getUrl.getValidateObjectExistence());
        assertEquals(Boolean.FALSE, getUrl.getUseAccelerateEndpoint());
        assertEquals(new S3SubpathStrategy.Exclude("/"), list.getSubpathStrategy());
        assertEquals(100, list.getPageSize());
        assertEquals(bucket, list.getBucket());
        assertEquals("token", list.getNextToken());
        assertEquals(new S3SubpathStrategy.Exclude("|"), listAll.getSubpathStrategy());
        assertEquals(named, listAll.getBucket());
        assertEquals(bucket, copy.getSourceBucket());
        assertEquals(named, copy.getDestinationBucket());
        assertEquals(bucket, S3RemoveOptions.builder().bucket(bucket).build().getBucket());
        assertEquals(bucket, S3RemoveManyOptions.builder().bucket(bucket).build().getBucket());
        assertEquals(bucket, S3GetPropertiesOptions.builder().bucket(bucket).build().getBucket());
        assertEquals(named, S3ListTransfersOptions.builder().bucket(named).build().getBucket());
        assertEquals(1_000, S3ListOptions.defaults().getPageSize());
        assertSame(S3AccessMethod.GET, S3GetUrlOptions.defaults().getMethod());
    }

    /** Every per-operation options type has defaults(), equal to what its empty builder builds. */
    @Test
    public void perOperationOptionsHaveDefaults() {
        assertEquals(S3UploadFileOptions.defaults(), S3UploadFileOptions.builder().build());
        assertEquals(S3UploadDataOptions.defaults(), S3UploadDataOptions.builder().build());
        assertEquals(S3DownloadFileOptions.defaults(), S3DownloadFileOptions.builder().build());
        assertEquals(S3DownloadDataOptions.defaults(), S3DownloadDataOptions.builder().build());
        assertEquals(S3GetUrlOptions.defaults(), S3GetUrlOptions.builder().build());
        assertEquals(S3ListOptions.defaults(), S3ListOptions.builder().build());
        assertEquals(S3ListAllOptions.defaults(), S3ListAllOptions.builder().build());
        assertEquals(S3RemoveOptions.defaults(), S3RemoveOptions.builder().build());
        assertEquals(S3RemoveManyOptions.defaults(), S3RemoveManyOptions.builder().build());
        assertEquals(S3CopyOptions.defaults(), S3CopyOptions.builder().build());
        assertEquals(S3GetPropertiesOptions.defaults(), S3GetPropertiesOptions.builder().build());
        assertEquals(S3ListTransfersOptions.defaults(), S3ListTransfersOptions.builder().build());
    }

    /** Paths, buckets, encryption, ranges, stall timeouts, strategies and enums have Java factories. */
    @Test
    public void factoriesAndConstantsAreCallable() {
        assertNotNull(S3Path.fromString("public/a.jpg"));
        assertNotNull(S3Path.fromIdentityId(id -> "private/" + id + "/a.jpg"));
        assertEquals(S3Bucket.fromOutputs("photos"), S3Bucket.fromOutputs("photos"));
        assertNotEquals(S3Bucket.fromOutputs("photos"), S3Bucket.fromBucketInfo(new S3BucketInfo("photos", "x")));
        assertNotEquals(S3ServerSideEncryption.AES256, S3ServerSideEncryption.AWS_KMS);
        assertSame(S3StallTimeout.Disabled.INSTANCE, S3StallTimeout.disabled());
        assertEquals(100L, ((S3ByteRange.From) S3ByteRange.from(100)).getFirst());
        assertEquals(new S3ByteRange.Closed(0, 9), S3ByteRange.closed(0, 9));
        assertEquals("|", ((S3SubpathStrategy.Exclude) S3SubpathStrategy.exclude("|")).getDelimiter());
        assertSame(S3SubpathStrategy.Include.INSTANCE, S3SubpathStrategy.include());
        assertEquals(2, S3AccessMethod.values().length);
        assertEquals(6, S3TransferState.values().length);
        assertSame(S3TransferState.PAUSED, S3TransferState.valueOf("PAUSED"));
    }

    /**
     * Models and results have public constructors, for test doubles, and Java getters.
     *
     * @throws MalformedURLException never: the URL is valid
     */
    @Test
    public void modelsAndResultsAreConstructible() throws MalformedURLException {
        S3Item item = new S3Item("public/a.jpg");
        S3Item full = new S3Item("public/a.jpg", 3L, Instant.Companion.fromEpochMilliseconds(0L), "\"etag\"",
            "image/jpeg", Collections.singletonMap("k", "v"), "v1");
        S3RemoveManyResult removed = new S3RemoveManyResult(
            Collections.singletonList(item), Collections.<S3RemoveManyResult.Failure>emptyList());
        S3RemoveManyResult partial = new S3RemoveManyResult(
            Collections.<S3Item>emptyList(),
            Collections.singletonList(new S3RemoveManyResult.Failure("public/b.jpg", null, null, null)),
            Collections.singletonList("public/c.jpg"));
        S3GetUrlResult url = new S3GetUrlResult(
            new URL("https://b.s3.amazonaws.com/a"), Instant.Companion.fromEpochSeconds(60L, 0));
        S3DownloadDataResult bytes = new S3DownloadDataResult(item, new byte[] {1, 2});
        S3TransferProgress progress = new S3TransferProgress(1L, 2L, S3TransferState.IN_PROGRESS);
        List<S3Item> items = Arrays.asList(item, full);

        assertNull(item.getSize());
        assertEquals("public/a.jpg", full.getPath());
        assertEquals(Long.valueOf(3L), full.getSize());
        assertEquals(Instant.Companion.fromEpochMilliseconds(0L), full.getLastModified());
        assertEquals("\"etag\"", full.getETag());
        assertEquals("image/jpeg", full.getContentType());
        assertEquals(Collections.singletonMap("k", "v"), full.getMetadata());
        assertEquals("v1", full.getVersionId());
        assertEquals(Collections.singletonList(item), removed.getRemovedItems());
        assertEquals(Collections.emptyList(), removed.getUnsentPaths());
        assertEquals(Collections.singletonList("public/c.jpg"), partial.getUnsentPaths());
        assertEquals("public/b.jpg", partial.getFailures().get(0).getPath());
        assertNull(partial.getFailures().get(0).getCode());
        assertEquals("https://b.s3.amazonaws.com/a", url.getUrl().toExternalForm());
        assertEquals(Instant.Companion.fromEpochSeconds(60L, 0), url.getExpiresAt());
        assertEquals(new S3GetUrlResult(new URL("https://b.s3.amazonaws.com/a"),
            Instant.Companion.fromEpochSeconds(60L, 0)), url);
        assertEquals(item, bytes.getItem());
        assertArrayEquals(new byte[] {1, 2}, bytes.getData());
        assertEquals(new S3DownloadDataResult(item, new byte[] {1, 2}), bytes);
        assertTrue(new S3ListResult(items, Collections.<String>emptyList(), "next").getHasNextPage());
        assertEquals("next", new S3ListResult(items, Collections.<String>emptyList(), "next").getNextToken());
        assertEquals(2, new S3ListAllResult(items, Collections.<String>emptyList()).getItems().size());
        assertEquals(new File("/tmp/a.jpg"), new S3DownloadResult(item, new File("/tmp/a.jpg")).getLocalFile());
        assertEquals(item, new S3DownloadResult(item, new File("/tmp/a.jpg")).getItem());
        assertEquals(item, new S3UploadResult(item).getItem());
        assertEquals(1L, progress.getTransferredBytes());
        assertEquals(Long.valueOf(2L), progress.getTotalBytes());
        assertSame(S3TransferState.IN_PROGRESS, progress.getState());
        assertEquals(Double.valueOf(0.5), progress.getFractionCompleted());
    }

    /** Every exception is constructible from Java and keeps its texts; three carry S3's status and code. */
    @Test
    public void exceptionsAreConstructibleAndCarryTheirFields() {
        AmplifyS3Exception notFound = new AmplifyS3NotFoundException(
            "The object does not exist.", "Check the path.", null, 404, "NoSuchKey");
        AmplifyS3Exception accessDenied = new AmplifyS3AccessDeniedException("m", "r", null, 403, "AccessDenied");
        AmplifyS3Exception service = new AmplifyS3ServiceException("m", "r", null, 503, "SlowDown");
        List<AmplifyS3Exception> others = Arrays.asList(
            new AmplifyS3CredentialsException("m", "r", null),
            new AmplifyS3ValidationException("m", "r", null),
            new AmplifyS3LocalFileException("m", "r", null),
            new AmplifyS3TransferException("m", "r", null),
            new AmplifyS3CancelledException("m", "r", null),
            new AmplifyS3ConfigurationException("m", "r", null),
            new AmplifyS3UnknownException("m", "r", null));

        assertEquals("The object does not exist.", notFound.getMessage());
        assertEquals("Check the path.", notFound.getRecoverySuggestion());
        assertEquals(Integer.valueOf(404), notFound.getStatusCode());
        assertEquals("NoSuchKey", notFound.getS3ErrorCode());
        assertEquals(Integer.valueOf(403), accessDenied.getStatusCode());
        assertEquals("AccessDenied", accessDenied.getS3ErrorCode());
        assertEquals(Integer.valueOf(503), service.getStatusCode());
        assertEquals("SlowDown", service.getS3ErrorCode());
        for (AmplifyS3Exception other : others) {
            assertEquals("m", other.getMessage());
            assertEquals("r", other.getRecoverySuggestion());
            assertNull(other.getStatusCode());
            assertNull(other.getS3ErrorCode());
        }
    }

    /**
     * The constructor's error is a checked AmplifyS3Exception, caught here without a lambda, so javac fails this file
     * if the constructors stop declaring it; an empty region fails before the client reads the context.
     */
    @Test
    public void constructorThrowsTheTypedCheckedException() {
        AmplifyS3ClientConfiguration configuration = new AmplifyS3ClientConfiguration("", "my-app-bucket");
        AmplifyS3Exception threeArguments = null;
        AmplifyS3Exception fourArguments = null;

        try {
            new AmplifyS3Client(context, credentials, configuration);
            fail("The 3-argument constructor returned.");
        } catch (AmplifyS3Exception error) {
            threeArguments = error;
        }
        try {
            new AmplifyS3Client(context, credentials, configuration, AmplifyS3ClientOptions.defaults());
            fail("The 4-argument constructor returned.");
        } catch (AmplifyS3Exception error) {
            fourArguments = error;
        }

        assertTrue(threeArguments instanceof AmplifyS3ValidationException);
        assertTrue(fourArguments instanceof AmplifyS3ValidationException);
        assertEquals("The region is empty or blank.", threeArguments.getMessage());
        assertEquals(threeArguments.getMessage(), fourArguments.getMessage());
        assertFalse(threeArguments.getRecoverySuggestion().isEmpty());
    }

    /**
     * Both amplify_outputs loaders are static and declare their checked exception, caught here without a lambda, so
     * javac fails this file if they stop declaring it; each throws AmplifyS3ConfigurationException.
     */
    @Test
    public void loadersAreStaticAndThrowTheTypedException() {
        AmplifyS3Exception fromJson = null;
        AmplifyS3Exception fromResource = null;

        try {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs("{}");
            fail("The JSON loader returned.");
        } catch (AmplifyS3Exception error) {
            fromJson = error;
        }
        try {
            AmplifyS3ClientConfiguration.fromAmplifyOutputs(contextWithoutRawResources(), 1);
            fail("The resource loader returned.");
        } catch (AmplifyS3Exception error) {
            fromResource = error;
        }

        assertTrue(fromJson instanceof AmplifyS3ConfigurationException);
        assertTrue(fromResource instanceof AmplifyS3ConfigurationException);
        assertEquals("amplify_outputs.json has no \"storage\" section.", fromJson.getMessage());
        assertEquals("amplify_outputs.json was not found in the app's raw resources.", fromResource.getMessage());
    }

    // A Context whose resources hold no raw resource; AGP's unit-test android.jar keeps constructors as no-ops.
    @SuppressWarnings("deprecation") // Resources' only public constructor
    private static Context contextWithoutRawResources() {
        Resources resources = new Resources(null, null, null) {
            @Override
            public InputStream openRawResource(int resourceId) {
                throw new Resources.NotFoundException();
            }
        };
        return new ContextWrapper(null) {
            @Override
            public Resources getResources() {
                return resources;
            }
        };
    }

    // Never run in PR 01, which can't build a client or list a transfer: compiles every client API and transfer
    // getter Java can call.
    @SuppressWarnings("unused")
    private void useEveryClientApi(AmplifyS3Client client, S3Transfer transfer) {
        S3Path path = S3Path.fromString("public/a.jpg");
        File local = new File("/tmp/a.jpg");
        S3Operation<S3UploadResult> upload = client.uploadFile(path, local);
        S3Operation<S3UploadResult> withOptions = client.uploadFile(path, local, S3UploadFileOptions.defaults());
        S3Operation<S3UploadResult> data = client.uploadData(path, new byte[] {1, 2, 3});
        S3Operation<S3DownloadResult> download = client.downloadFile(path, local, S3DownloadFileOptions.defaults());
        S3Operation<S3DownloadDataResult> bytes = client.downloadData(path);
        upload.pause();
        upload.resume();
        upload.cancel();
        String transferId = withOptions.getTransferId();
        S3TransferState state = data.getState();
        S3Client sdk = client.getS3Client();
        S3Transfer.Kind kind = transfer.getKind();
        client.close();
        assertNotNull(transferId + state + sdk + download.getProgress() + bytes.getTransferId()
            + client.uploadData(path, new byte[0], S3UploadDataOptions.defaults()).getState()
            + client.downloadFile(path, local).getState()
            + client.downloadData(path, S3DownloadDataOptions.defaults()).getState()
            + transfer.getTransferId() + transfer.getPath() + transfer.getBucket() + transfer.getLocalFile()
            + transfer.getCreatedAt() + ((S3Transfer.Kind.Upload) kind).getOperation().getTransferId()
            + new S3Transfer.Kind.Download(download).getOperation().getState());
    }
}
