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
import androidx.test.core.app.ApplicationProvider;

import com.amplifyframework.foundation.credentials.AwsCredentials;
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import aws.sdk.kotlin.services.s3.S3Client;
import kotlin.coroutines.Continuation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * The constructors a Java app calls, with a real application context, which Robolectric provides; building the SDK
 * client needs it too. No request is sent.
 */
@RunWith(RobolectricTestRunner.class)
public class AmplifyS3ClientConstructorJavaTest {
    /** Bounds each test, as for every Robolectric test in the module. */
    @Rule
    public Timeout timeout = Timeout.seconds(60);

    private final AwsCredentialsProvider<AwsCredentials> credentials =
        (Continuation<? super AwsCredentials> continuation) -> new AwsCredentials.Static("AKIDEXAMPLE", "secret");

    /**
     * Both constructors build a client whose SDK client targets the configured region.
     *
     * @throws AmplifyS3Exception never: the configuration and options are valid
     */
    @Test
    public void bothConstructorsBuildAClient() throws AmplifyS3Exception {
        Context context = ApplicationProvider.getApplicationContext();
        AmplifyS3ClientConfiguration configuration = new AmplifyS3ClientConfiguration("eu-west-1", "my-app-bucket");
        AmplifyS3ClientOptions options = AmplifyS3ClientOptions.builder()
            .defaultUrlExpirationSeconds(3_600)
            .configureClient(builder -> builder.setForcePathStyle(true))
            .build();

        AmplifyS3Client threeArguments = new AmplifyS3Client(context, credentials, configuration);
        AmplifyS3Client fourArguments = new AmplifyS3Client(context, credentials, configuration, options);
        S3Client.Config threeConfig = threeArguments.getS3Client().getConfig();
        S3Client.Config fourConfig = fourArguments.getS3Client().getConfig();

        assertEquals("eu-west-1", threeConfig.getRegion());
        assertFalse(threeConfig.getForcePathStyle());
        assertEquals("eu-west-1", fourConfig.getRegion());
        assertTrue(fourConfig.getForcePathStyle());
        assertNotSame(threeArguments.getS3Client(), fourArguments.getS3Client());
    }
}
