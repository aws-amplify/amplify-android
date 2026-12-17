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
package com.amplifyframework.appsync

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSignedBodyHeader
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningConfig
import aws.smithy.kotlin.runtime.auth.awssigning.DefaultAwsSigner
import aws.smithy.kotlin.runtime.http.DeferredHeaders
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.net.url.Url
import aws.smithy.kotlin.runtime.net.url.UrlEncoding
import com.amplifyframework.foundation.credentials.toSmithyProvider
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer

/**
 * Applies an [AppSyncClientAuthorizer]'s credentials to an outbound HTTP request.
 *
 * Every credential source is itself a suspend function, so all five auth modes are covered by a single
 * `when` rather than one class per mode.
 *
 * @param region The signing region, resolved by [AppSyncEndpointParser] or set explicitly.
 */
internal class AppSyncRequestDecorator(private val region: String) {

    /**
     * Returns [request] with the authorizer's credentials attached.
     *
     * @throws AppSyncTokenFetchException if a token or API key supplier fails.
     * @throws AppSyncSigningException if SigV4 signing fails.
     */
    suspend fun decorate(request: Request, authorizer: AppSyncClientAuthorizer): Request = when (authorizer) {
        is AppSyncClientAuthorizer.ApiKey ->
            request.withHeader(API_KEY_HEADER, authorizer.fetchApiKey.fetch("API key"))

        is AppSyncClientAuthorizer.UserPools ->
            request.withHeader(AUTHORIZATION_HEADER, authorizer.fetchToken.fetch("User Pools token"))

        is AppSyncClientAuthorizer.Oidc ->
            request.withHeader(AUTHORIZATION_HEADER, authorizer.fetchToken.fetch("OIDC token"))

        is AppSyncClientAuthorizer.Lambda ->
            request.withHeader(AUTHORIZATION_HEADER, authorizer.fetchToken.fetch("Lambda authorization token"))

        is AppSyncClientAuthorizer.Iam -> request.signed(authorizer)
    }

    private fun Request.withHeader(name: String, value: String) = newBuilder().header(name, value).build()

    /**
     * Produces authorization as a **header map** rather than a decorated request.
     *
     * The WebSocket protocol needs this shape twice, and neither is an HTTP request the client sends:
     * the handshake carries these headers on the upgrade request, and every `start` message embeds
     * them in `payload.extensions.authorization`. AppSync authorizes each subscription separately from
     * the connection, so the two differ in what gets signed.
     *
     * Every mode must carry `host`, and API key must additionally carry `x-amz-date`; AppSync rejects
     * a connection whose authorization object omits them with a routing error rather than an auth
     * error. The SigV4 path already covers `host`, because the signature is computed over it.
     *
     * @param authorizer The authorizer to draw credentials from.
     * @param httpEndpoint The API's HTTP endpoint. SigV4 signs against this, not the `wss://` URL, and
     *   `host` is this endpoint's host rather than the realtime one's.
     * @param body The request document for a subscription, or null for the connection handshake.
     *   A null body signs `{}` against `{endpoint}/connect`; a present body is signed against
     *   `{endpoint}` itself.
     * @throws AppSyncTokenFetchException if a token or API key supplier fails.
     * @throws AppSyncSigningException if SigV4 signing fails.
     * @throws AppSyncEndpointResolutionException if no host can be read from [httpEndpoint].
     */
    suspend fun authorizationHeaders(
        authorizer: AppSyncClientAuthorizer,
        httpEndpoint: String,
        body: String? = null
    ): Map<String, String> = when (authorizer) {
        is AppSyncClientAuthorizer.ApiKey -> mapOf(
            HOST_KEY to httpEndpoint.host(),
            AMZ_DATE_KEY to iso8601Now(),
            API_KEY_HEADER to authorizer.fetchApiKey.fetch("API key")
        )

        is AppSyncClientAuthorizer.UserPools -> mapOf(
            HOST_KEY to httpEndpoint.host(),
            AUTHORIZATION_KEY to authorizer.fetchToken.fetch("User Pools token")
        )

        is AppSyncClientAuthorizer.Oidc -> mapOf(
            HOST_KEY to httpEndpoint.host(),
            AUTHORIZATION_KEY to authorizer.fetchToken.fetch("OIDC token")
        )

        is AppSyncClientAuthorizer.Lambda -> mapOf(
            HOST_KEY to httpEndpoint.host(),
            AUTHORIZATION_KEY to authorizer.fetchToken.fetch("Lambda authorization token")
        )

        is AppSyncClientAuthorizer.Iam -> {
            val url = if (body == null) "$httpEndpoint$CONNECT_PATH_SUFFIX" else httpEndpoint
            val signable = Request.Builder()
                .url(url)
                .header(ACCEPT_HEADER, WEBSOCKET_ACCEPT)
                .header(CONTENT_TYPE_HEADER, WEBSOCKET_CONTENT_TYPE)
                .post((body ?: EMPTY_BODY).toRequestBody(WEBSOCKET_CONTENT_TYPE.toMediaType()))
                .build()
            signable.signed(authorizer).headers.toMap()
        }
    }

    private fun String.host(): String = AppSyncEndpointParser.hostOf(this)
        ?: throw AppSyncEndpointResolutionException(
            message = "Could not read a host from the endpoint URL '$this'."
        )

    /** An ISO8601 basic-format UTC timestamp, the form AppSync expects for `x-amz-date`. */
    private fun iso8601Now(): String = AMZ_DATE_FORMAT.format(Instant.now())

    /**
     * Invokes a credential supplier, translating any failure into a typed exception. A supplier is
     * customer code, so it can throw anything.
     *
     * Cancellation is rethrown rather than translated: on the JVM `CancellationException` is an
     * `Exception`, so without this a cancelled caller would be reported as a failed token fetch.
     */
    private suspend fun (suspend () -> String).fetch(description: String): String = try {
        this()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        throw AppSyncTokenFetchException(
            message = "Fetching the $description failed.",
            cause = error
        )
    }

    /**
     * Signs the request with SigV4.
     *
     * Calls the suspending smithy signer directly. This path suspends all the way down, so the signer
     * needs no blocking wrapper.
     *
     * `DefaultAwsSigner` is `@InternalApi` in smithy-kotlin, so the opt-in is unavoidable: smithy
     * exposes no public signer entry point.
     */
    @OptIn(InternalApi::class)
    private suspend fun Request.signed(authorizer: AppSyncClientAuthorizer.Iam): Request {
        val bodyBytes = body.toByteArray()

        val signable = HttpRequest(
            method = HttpMethod.parse(method),
            url = Url.parse(url.toUri().toString(), UrlEncoding.All),
            headers = Headers {
                this@signed.headers.names().forEach { name ->
                    appendAll(name, this@signed.headers.values(name))
                }
                // The signature covers Host, so it must be present before signing.
                set(HOST_HEADER, this@signed.url.host)
            },
            body = HttpBody.fromBytes(bodyBytes),
            trailingHeaders = DeferredHeaders.Empty
        )

        val signed = try {
            val config = AwsSigningConfig {
                region = this@AppSyncRequestDecorator.region
                service = APPSYNC_SERVICE_NAME
                credentials = authorizer.credentialsProvider.toSmithyProvider().resolve()
                // AppSync expects the path to be URI-encoded twice, as most services do. S3 is the
                // notable exception, and getting this wrong fails signing with no useful diagnostic.
                useDoubleUriEncode = true
                signedBodyHeader = AwsSignedBodyHeader.X_AMZ_CONTENT_SHA256
            }
            DefaultAwsSigner.sign(signable, config).output
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            throw AppSyncSigningException(
                message = "Signing the request with SigV4 failed.",
                cause = error
            )
        }

        // Rebuild the OkHttp request from the signed one, reapplying the content type through the body
        // because OkHttp takes it from the body's MediaType rather than from a header on the builder.
        //
        // The content type is not carried on `headers` — OkHttp derives it from the body when the call
        // is made — so it is neither signed nor recoverable from the signed request, and the value the
        // caller posted has to be restated here.
        val builder = Request.Builder().url(url)
        signed.headers.entries().forEach { (name, values) ->
            values.forEach { value -> builder.addHeader(name, value) }
        }

        val mediaType = body?.contentType() ?: DEFAULT_CONTENT_TYPE.toMediaType()
        return builder.method(method, body?.let { bodyBytes.toRequestBody(mediaType) }).build()
    }

    private fun RequestBody?.toByteArray(): ByteArray {
        if (this == null) return ByteArray(0)
        return try {
            Buffer().also { writeTo(it) }.readByteArray()
        } catch (error: Exception) {
            throw AppSyncSigningException(
                message = "The request body could not be read, so the SigV4 signature could not be computed.",
                cause = error
            )
        }
    }

    private companion object {
        const val API_KEY_HEADER = "x-api-key"
        const val AUTHORIZATION_HEADER = "authorization"
        const val HOST_HEADER = "Host"
        const val CONTENT_TYPE_HEADER = "content-type"
        const val ACCEPT_HEADER = "accept"
        const val DEFAULT_CONTENT_TYPE = "application/json"
        const val APPSYNC_SERVICE_NAME = "appsync"

        // Keys of the connection authorization object, not header names. That object reaches AppSync as
        // JSON, where `Authorization` and `authorization` are two different keys — so this spelling is
        // load-bearing, and cannot be shared with AUTHORIZATION_HEADER above, which names an HTTP
        // header and is matched case-insensitively.
        const val AUTHORIZATION_KEY = "Authorization"
        const val HOST_KEY = "host"
        const val AMZ_DATE_KEY = "x-amz-date"

        val AMZ_DATE_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)

        // The WebSocket handshake and start messages are signed with these exact values. The signature
        // covers them, so altering either would invalidate it.
        const val WEBSOCKET_ACCEPT = "application/json, text/javascript"
        const val WEBSOCKET_CONTENT_TYPE = "application/json; charset=UTF-8"
        const val CONNECT_PATH_SUFFIX = "/connect"
        const val EMPTY_BODY = "{}"
    }
}
