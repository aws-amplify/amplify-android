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
package com.amplifyframework.storage.s3.client.internal

import android.content.Context
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.withConfig
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.useragent.AmplifyUserAgentInterceptor
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.BuildConfig
import com.amplifyframework.storage.s3.client.S3ClientConfigurationProvider
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.client.ClientLifecycle
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.RecordingCredentialsProvider
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import java.lang.ref.WeakReference

/** The component name of the client's user-agent token, `md/amplify-s3#<version>`. */
internal const val USER_AGENT_COMPONENT = "amplify-s3"

/** What the constructor builds: the public SDK client, and the state behind the client's APIs. */
internal class ClientParts(val s3Client: S3Client, val core: ClientCore)

/**
 * The constructor's work, with no I/O: validate, build the SDK client and the root copy the client's own requests
 * derive from, register the client's context for each configured scope, then launch the warm start (§5.4), which
 * runs off this thread. No coordinator, store or work is made here. The context and the runtime hold [owner], the
 * client being built, only weakly, and the runtime its context too, so the GC can collect it even when its providers
 * reach it. A context a transfer, an effect or an abort still holds is then closed as close() closes it (D36).
 *
 * @throws AmplifyS3ValidationException for an invalid value or a `configureClient` guard, the first in order.
 * @throws AmplifyS3ConfigurationException if the SDK client can't be built.
 */
internal fun createClient(
    context: Context,
    credentialsProvider: AwsCredentialsProvider<AwsCredentials>,
    configuration: AmplifyS3ClientConfiguration,
    options: AmplifyS3ClientOptions,
    dependencies: ClientDependencies,
    owner: AmplifyS3Client
): ClientParts {
    val settings = ClientSettings.validate(configuration, options)
    val appContext: Context = context.applicationContext ?: context
    val s3Client = buildS3Client(
        region = settings.configuration.region,
        credentials = RecordingCredentialsProvider(credentialsProvider),
        configureClient = options.configureClient,
        httpEngine = dependencies.httpEngine
    )
    // Made before the app can close s3Client, so a closed s3Client leaves every copy working.
    val root = try {
        s3Client.withConfig { }
    } catch (e: Exception) {
        s3Client.close()
        throw sdkClientFailure(e)
    }
    // Getting the process's runtime reads nothing from the context; its I/O lane is where the SDK clients close.
    val runtime = dependencies.runtime ?: TransferRuntime.get(appContext)
    val serviceContext = ServiceContext(
        settings = settings,
        identityIdProvider = options.identityIdProvider,
        clients = SdkClientCache(root, settings.configuration.region),
        client = WeakReference(owner),
        closeOn = runtime.environment.dispatchers.io,
        logger = dependencies.logger
    )
    // The context of each client the GC collected without close(), if still held, is closed first, at the registry's
    // sweep point, outside its lock (D36, D54); this one is tracked from now on.
    runtime.collectedClients.closeCollected()
    runtime.collectedClients.track(owner, serviceContext)
    // Lock-only: configureClient has already run, so no app code runs under the registry's lock.
    runtime.registry.register(serviceContext, settings.configuredScopes)
    if (settings.defaultUrlExpirationExceedsS3Maximum) {
        dependencies.logger.warn {
            "defaultUrlExpiration is ${settings.defaultUrlExpiration.inWholeSeconds} seconds, but S3 refuses a " +
                "presigned URL that is valid for more than ${ClientSettings.MAXIMUM_URL_EXPIRATION_SECONDS} seconds " +
                "(7 days)."
        }
    }
    val lifecycle = ClientLifecycle(serviceContext)
    // Last: it only launches, so WorkManager and the stores are read off this thread, once the context is registered.
    runtime.warmStart(settings.configuredScopes, serviceContext)
    return ClientParts(s3Client, ClientCore(appContext, serviceContext, lifecycle, dependencies, runtime, owner))
}

/**
 * The SDK client for [region], built in this order: the region, the recording credentials, S3 Express session auth
 * off, the test engine if any, then `configureClient`, its guards, and the user-agent interceptor. Never
 * `S3Client.fromEnvironment`, which takes an endpoint and other settings from the environment and profile files.
 *
 * @throws AmplifyS3ValidationException if `configureClient` changed the region or turned on acceleration; the SDK
 *   builds its configuration after the block, so a guard fails before a build failure.
 * @throws AmplifyS3ConfigurationException if the SDK client can't be built, `configureClient` throwing included.
 */
internal fun buildS3Client(
    region: String,
    credentials: RecordingCredentialsProvider,
    configureClient: S3ClientConfigurationProvider?,
    httpEngine: HttpClientEngine?
): S3Client = try {
    S3Client {
        this.region = region
        credentialsProvider = credentials
        // SigV4 for directory buckets too, so the credentials provider runs in the calling coroutine.
        disableS3ExpressSessionAuth = true
        httpEngine?.let { httpClient = it }
        configureClient?.applyConfiguration(this)
        checkConfigureClientGuards(region)
        interceptors += AmplifyUserAgentInterceptor(USER_AGENT_COMPONENT, BuildConfig.VERSION_NAME)
    }
} catch (e: AmplifyS3Exception) {
    throw e
} catch (e: Exception) {
    throw sdkClientFailure(e)
}

// The client's own copies key s3Client by its region without acceleration, and set both for themselves.
private fun S3Client.Config.Builder.checkConfigureClientGuards(expectedRegion: String) {
    val changedRegion = region
    if (changedRegion != expectedRegion) {
        throw AmplifyS3ValidationException(
            "configureClient changed the region from \"$expectedRegion\" to " +
                (changedRegion?.let { "\"$it\"" } ?: "null") + ".",
            "Set AmplifyS3ClientConfiguration.region instead."
        )
    }
    if (enableAccelerate == true) {
        throw AmplifyS3ValidationException(
            "configureClient turned on S3 Transfer Acceleration.",
            "Set AmplifyS3ClientOptions.useAccelerateEndpoint to accelerate uploads, downloads and URLs. For an " +
                "accelerated S3Client, copy s3Client with withConfig { enableAccelerate = true }."
        )
    }
}

private fun sdkClientFailure(error: Exception) = AmplifyS3ConfigurationException(
    "The S3 SDK client could not be built.",
    "Check what configureClient sets, and any AWS_ environment variables or aws. system properties the app sets.",
    RedactedCause(error)
)
