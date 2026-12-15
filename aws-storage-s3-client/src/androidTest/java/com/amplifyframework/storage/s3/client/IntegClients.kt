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
import androidx.annotation.RawRes
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.auth.CognitoCredentialsProvider
import com.amplifyframework.auth.cognito.AWSCognitoAuthPlugin
import com.amplifyframework.core.Amplify
import com.amplifyframework.core.configuration.AmplifyOutputs
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.credentials.toAwsCredentialsProvider

/**
 * Clients for the test backend, set up once per process from amplify_outputs.json and signed as a guest, since nothing
 * signs in; each member skips the calling test when the file is missing, and fails it when the file can't be used.
 */
internal object IntegClients {
    // Amplify.configure runs once per process, so a failed setup is kept and rethrown rather than retried.
    private var setup: Result<Backend>? = null

    /** The default bucket and region, and the named buckets, as fromAmplifyOutputs reads them. */
    val configuration: AmplifyS3ClientConfiguration
        get() = backend().configuration

    /** The Cognito session's AWS credentials; fetching them waits on Amplify Auth, which ignores cancellation. */
    val credentialsProvider: AwsCredentialsProvider<AwsCredentials>
        get() = backend().credentialsProvider

    /** The Cognito session's identity ID; a path built from it must still be under the test's [TestPrefix]. */
    val identityIdProvider: IdentityIdProvider
        get() = backend().identityIdProvider

    /** A client for the default bucket with these credentials and identity ID; [options] runs after they are set. */
    fun client(options: AmplifyS3ClientOptions.Builder.() -> Unit = {}): AmplifyS3Client {
        val backend = backend()
        return AmplifyS3Client(
            ApplicationProvider.getApplicationContext(),
            backend.credentialsProvider,
            backend.configuration,
            AmplifyS3ClientOptions.builder().identityIdProvider(backend.identityIdProvider).apply(options).build()
        )
    }

    @Synchronized
    private fun backend(): Backend {
        val outputs = IntegConfig.amplifyOutputs()
        val result = setup ?: runCatching { Backend.load(outputs) }.also { setup = it }
        return result.getOrThrow()
    }

    private class Backend(
        val configuration: AmplifyS3ClientConfiguration,
        val credentialsProvider: AwsCredentialsProvider<AwsCredentials>,
        val identityIdProvider: IdentityIdProvider
    ) {
        companion object {
            fun load(@RawRes outputs: Int): Backend {
                val context = ApplicationProvider.getApplicationContext<Context>()
                Amplify.Auth.addPlugin(AWSCognitoAuthPlugin())
                Amplify.configure(AmplifyOutputs(outputs), context)
                val cognito = CognitoCredentialsProvider()
                return Backend(
                    configuration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(context, outputs),
                    credentialsProvider = cognito.toAwsCredentialsProvider(),
                    identityIdProvider = IdentityIdProvider { cognito.getIdentityId() }
                )
            }
        }
    }
}
