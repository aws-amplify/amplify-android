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

package com.amplifyframework.appsync;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

/**
 * Verifies that {@link AmplifyAppSyncClient.Configuration} can be built idiomatically from Java:
 * a fluent builder, and configurator lambdas that need no {@code return Unit.INSTANCE}.
 */
public class AmplifyAppSyncClientConfigurationJavaTest {
    private static final String ENDPOINT = "https://abc123.appsync-api.eu-west-1.amazonaws.com/graphql";

    /** Every field can be set through the fluent builder. */
    @Test
    public void builderSetsEveryField() {
        AppSyncAuthorization authorization =
            new AppSyncAuthorization.Single(new AppSyncClientAuthorizer.ApiKey("da2-fakekey"));

        AmplifyAppSyncClient.Configuration configuration = AmplifyAppSyncClient.Configuration.builder()
            .endpoint(ENDPOINT)
            .authorization(authorization)
            .region("us-west-2")
            .build();

        assertEquals(ENDPOINT, configuration.getEndpoint());
        assertSame(authorization, configuration.getAuthorization());
        assertEquals("us-west-2", configuration.getRegion());
        assertNull(configuration.getHttpClientConfigurator());
        assertNull(configuration.getWebSocketClientConfigurator());
    }

    /** The region is inferred from the endpoint when it is not set. */
    @Test
    public void regionIsInferredWhenNotSet() {
        AmplifyAppSyncClient.Configuration configuration = AmplifyAppSyncClient.Configuration.builder()
            .endpoint(ENDPOINT)
            .authorization(new AppSyncAuthorization.Single(new AppSyncClientAuthorizer.ApiKey("da2-fakekey")))
            .build();

        assertEquals("eu-west-1", configuration.getRegion());
    }

    /** Configurators are plain lambdas, and the ones passed are the ones applied. */
    @Test
    public void configuratorsAreJavaLambdas() {
        AmplifyAppSyncClient.Configuration configuration = AmplifyAppSyncClient.Configuration.builder()
            .endpoint(ENDPOINT)
            .authorization(new AppSyncAuthorization.Single(new AppSyncClientAuthorizer.ApiKey("da2-fakekey")))
            .httpClientConfigurator(builder -> builder.callTimeout(7, TimeUnit.SECONDS))
            .webSocketClientConfigurator(builder -> builder.pingInterval(3, TimeUnit.SECONDS))
            .build();

        OkHttpClient.Builder http = new OkHttpClient.Builder();
        configuration.getHttpClientConfigurator().invoke(http);
        OkHttpClient.Builder webSocket = new OkHttpClient.Builder();
        configuration.getWebSocketClientConfigurator().invoke(webSocket);

        assertEquals(7_000, http.build().callTimeoutMillis());
        assertEquals(3_000, webSocket.build().pingIntervalMillis());
    }

    /** A missing required field fails at build time rather than on first use. */
    @Test
    public void missingEndpointFailsAtBuild() {
        AmplifyAppSyncClient.Configuration.Builder builder = AmplifyAppSyncClient.Configuration.builder()
            .authorization(new AppSyncAuthorization.Single(new AppSyncClientAuthorizer.ApiKey("da2-fakekey")));

        assertThrows(IllegalArgumentException.class, builder::build);
    }
}
