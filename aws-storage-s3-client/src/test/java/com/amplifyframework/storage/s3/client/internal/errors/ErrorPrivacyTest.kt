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

import aws.sdk.kotlin.runtime.ConfigurationException
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.identity.IdentityProviderException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testCredentials
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.FileNotFoundException
import java.io.IOException
import java.net.UnknownHostException
import java.nio.file.NoSuchFileException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The privacy suite (D25): for every error source in [sources], no key, identity ID, presigned-URL parameter, local
 * path or foreign message reaches an error's message, recovery suggestion, `toString()` or stack trace, except that the
 * app's own provider's throwable stays the cause and prints in the stack trace as the provider wrote it (D25 (2)). A PR
 * that adds an error source adds its rows to [sources].
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class ErrorPrivacyTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val identityId = "us-east-1:abcd"
    private val key = "private/$identityId/photo.jpg"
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

    /**
     * One error source: how its error comes about, the foreign text the error underneath holds, and whether that
     * holds a whole secret too.
     */
    private class Source(
        val name: String,
        val foreign: String,
        val holdsSecret: Boolean = true,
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
        Source("the app's credentials provider failing during a request", "The session expired.", false) {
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
        }
    )

    @Test
    fun `no error source puts a key, an identity ID, a presigned URL, a path or a foreign message in any rendering`() =
        runTest(timeout = 100.seconds) {
            // Given: every error source the client has, each with the foreign text it carries
            sources.forEach { source ->
                // When
                val error = source.error()

                // Then: no rendering holds a secret or the foreign text; every cause is a surrogate, except the app's
                // own provider's throwable, which stays the cause as it is (D25 (2)), so the stack trace prints its
                // message, and holds no secret here
                withClue(source.name) {
                    val renderings = listOf(
                        error.message.orEmpty(),
                        error.localizedMessage.orEmpty(),
                        error.recoverySuggestion,
                        error.toString(),
                        error.stackTraceToString()
                    )
                    secrets.forEach { secret -> renderings.forEach { it shouldNotContain secret } }
                    val raw = error.cause !is RedactedCause
                    if (raw) {
                        error.cause.shouldBeInstanceOf<IllegalStateException>()
                        error.stackTraceToString() shouldContain source.foreign
                    } else {
                        renderings.forEach { it shouldNotContain source.foreign }
                        generateSequence(error.cause) { it.cause }.forEach { it.shouldBeInstanceOf<RedactedCause>() }
                    }
                }
            }
        }

    @Test
    fun `each source's error underneath holds its foreign text and a secret, so the suite checks something`() =
        runTest(timeout = 100.seconds) {
            // Given: every error source
            sources.forEach { source ->
                // When: the error underneath is rendered, the response body the SDK kept included
                val error = source.error()
                val original = (error.cause as? RedactedCause)?.original() ?: error.cause!!
                val rendered = generateSequence(original) { it.cause }.joinToString("\n") { it.toString() } +
                    ((original as? ServiceException)?.httpResponse?.body as? HttpBody.Bytes)?.bytes()?.decodeToString()
                        .orEmpty()

                // Then: it holds the foreign text, and a secret where the source says so
                withClue(source.name) {
                    rendered shouldContain source.foreign
                    secrets.any { it in rendered } shouldBe source.holdsSecret
                }
            }
        }
}
