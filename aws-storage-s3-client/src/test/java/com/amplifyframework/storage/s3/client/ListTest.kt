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

import aws.sdk.kotlin.services.s3.model.CommonPrefix
import aws.sdk.kotlin.services.s3.model.EncodingType
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Request
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Response
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.OperationRecorder
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.queryParameters
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** list through a real SDK client whose HTTP engine records each request and answers it; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class ListTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "eu-west-1"))
    )

    // A continuation token with the "+", "/" and "=" of base64.
    private val token = "1ueGcxLPRx1Tr+XYExHnhbYLgveDs2J/wm36Hy4vbOwM="

    /** What a failure should be. */
    private data class Expected(
        val type: KClass<out AmplifyS3Exception>,
        val message: String,
        val suggestion: String,
        val statusCode: Int? = null,
        val s3ErrorCode: String? = null
    )

    private infix fun AmplifyS3Exception.shouldMatch(expected: Expected) = withClue(expected.message) {
        this::class shouldBe expected.type
        message shouldBe expected.message
        recoverySuggestion shouldBe expected.suggestion
        statusCode shouldBe expected.statusCode
        s3ErrorCode shouldBe expected.s3ErrorCode
    }

    // Each renders the error a caller or a log sink can see; none may hold the prefix.
    private fun AmplifyS3Exception.shouldNotShow(prefix: String) = listOf(
        message.orEmpty(),
        recoverySuggestion,
        toString(),
        stackTraceToString()
    ).forEach { it shouldNotContain prefix }

    // A 200 ListObjectsV2 response whose ListBucketResult holds [elements], as S3 sends it.
    private fun listResponse(elements: String): HttpResponse = s3Response(
        200,
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ListBucketResult " +
            "xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">$elements</ListBucketResult>"
    )

    // An engine that answers every request with an empty last page.
    private fun emptyPages() = CapturingHttpEngine { listResponse("<IsTruncated>false</IsTruncated>") }

    // The request's query as sent, still percent-encoded, in order.
    private val HttpRequest.query: List<Pair<String, String>>
        get() = URL(url.toString()).queryParameters

    @Test
    fun `list sends one ListObjectsV2 for the bucket and prefix, asking S3 to URL-encode the keys`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose ListObjectsV2 output is replaced by one
            // with no field set
            val engine = emptyPages()
            val recorder = OperationRecorder(output = ListObjectsV2Response { })
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine
            )

            // When
            val page = client.list(S3Path.fromString("photos/a b")).shouldBeSuccess().data

            // Then: one ListObjectsV2 whose input is the default bucket, the path as the prefix byte for byte,
            // max-keys 1,000 and the url encoding type, every other field unset, so no delimiter and no token; the
            // page is empty and the last
            recorder.operations shouldBe listOf(
                "ListObjectsV2" to ListObjectsV2Request {
                    bucket = "my-app-bucket"
                    prefix = "photos/a b"
                    maxKeys = 1_000
                    encodingType = EncodingType.Url
                }
            )
            engine.requests.size shouldBe 1
            page shouldBe S3ListResult(emptyList(), emptyList(), null)
            page.hasNextPage shouldBe false
        }

    @Test
    fun `the subpath strategy, page size and token become the delimiter, max-keys and continuation token, as given`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, each answered with an empty output
            val recorder = OperationRecorder(output = ListObjectsV2Response { })
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = emptyPages()
            )
            fun expected(delimiter: String? = null, maxKeys: Int = 1_000, token: String? = null) =
                ListObjectsV2Request {
                    bucket = "my-app-bucket"
                    prefix = "photos/"
                    this.delimiter = delimiter
                    this.maxKeys = maxKeys
                    continuationToken = token
                    encodingType = EncodingType.Url
                }
            // An emoji, its two UTF-16 halves paired, unlike a cut one.
            val emoji = "\uD83D\uDCC1"
            val cases = listOf(
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Include } to expected(),
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude() } to expected(delimiter = "/"),
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("-") } to expected(delimiter = "-"),
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("::") } to expected(delimiter = "::"),
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude(" ") } to expected(delimiter = " "),
                S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude(emoji) } to expected(delimiter = emoji),
                S3ListOptions { pageSize = 1 } to expected(maxKeys = 1),
                S3ListOptions { pageSize = 1_001 } to expected(maxKeys = 1_001),
                S3ListOptions { pageSize = Int.MAX_VALUE } to expected(maxKeys = Int.MAX_VALUE),
                S3ListOptions { nextToken = token } to expected(token = token),
                S3ListOptions.builder().subpathStrategy(S3SubpathStrategy.exclude()).pageSize(2).nextToken(token)
                    .build() to expected(delimiter = "/", maxKeys = 2, token = token)
            )

            // When
            cases.forEach { (options, _) -> client.list(S3Path.fromString("photos/"), options).shouldBeSuccess() }

            // Then: Include sends no delimiter and Exclude its own, unchanged; each page size and the token are sent
            // as given; every other field is as with the default options
            recorder.operations.map { it.second } shouldBe cases.map { it.second }
        }

    @Test
    fun `the request is a GET of the bucket with ListObjectsV2's query, each value encoded by the SDK`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose HTTP engine records requests and answers each with an empty last page
            val engine = emptyPages()
            val client = testClient(engine = engine)

            // When: "photos/a b/" is listed with the default options, then with Exclude, a page size of 2 and a token
            client.list(S3Path.fromString("photos/a b/")).shouldBeSuccess()
            client.list(
                S3Path.fromString("photos/a b/"),
                S3ListOptions {
                    subpathStrategy = S3SubpathStrategy.Exclude()
                    pageSize = 2
                    nextToken = token
                }
            ).shouldBeSuccess()

            // Then: both are GETs of "/" on the default bucket's regional host, signed for us-east-1; the query has
            // list-type 2, encoding-type url, max-keys and the prefix, and the second also the delimiter and the
            // token, each percent-encoded by the SDK, so the token's "+" isn't read as a space
            val host = "https://my-app-bucket.s3.us-east-1.amazonaws.com/"
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.GET to "$host?list-type=2&encoding-type=url&max-keys=1000&prefix=photos%2Fa%20b%2F",
                HttpMethod.GET to
                    "$host?list-type=2&continuation-token=1ueGcxLPRx1Tr%2BXYExHnhbYLgveDs2J%2Fwm36Hy4vbOwM" +
                    "%3D&delimiter=%2F&encoding-type=url&max-keys=2&prefix=photos%2Fa%20b%2F"
            )
            engine.requests.forEach { it.authorization shouldContain "/us-east-1/s3/aws4_request" }
        }

    @Test
    fun `every field of the items, the excluded subpaths and the next token come from S3's response`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering with url-encoded keys and prefixes: two objects with every field, among them a 5 TiB
            // size, a quoted multipart ETag and fields the item has none for (checksum, owner, storage class, restore
            // status); two common prefixes; and both a ContinuationToken and a NextContinuationToken
            val engine = CapturingHttpEngine {
                listResponse(
                    "<Name>my-app-bucket</Name><Prefix>photos/</Prefix><Delimiter>/</Delimiter><MaxKeys>4</MaxKeys>" +
                        "<EncodingType>url</EncodingType><KeyCount>4</KeyCount><IsTruncated>true</IsTruncated>" +
                        "<ContinuationToken>token-1</ContinuationToken>" +
                        "<NextContinuationToken>token-2</NextContinuationToken>" +
                        "<Contents><Key>photos/a+b.jpg</Key><LastModified>2015-10-21T07:28:00.000Z</LastModified>" +
                        "<ETag>&quot;3858f62230ac3c915f300c664312c11f-9&quot;</ETag>" +
                        "<ChecksumAlgorithm>CRC32</ChecksumAlgorithm><ChecksumType>COMPOSITE</ChecksumType>" +
                        "<Size>5497558138880</Size><Owner><DisplayName>owner</DisplayName><ID>0123456789abcdef</ID>" +
                        "</Owner><StorageClass>STANDARD</StorageClass></Contents>" +
                        "<Contents><Key>photos/c.txt</Key><LastModified>2024-02-29T23:59:59Z</LastModified>" +
                        "<ETag>&quot;d41d8cd98f00b204e9800998ecf8427e&quot;</ETag><Size>0</Size>" +
                        "<StorageClass>GLACIER</StorageClass><RestoreStatus><IsRestoreInProgress>true" +
                        "</IsRestoreInProgress></RestoreStatus></Contents>" +
                        "<CommonPrefixes><Prefix>photos/2015/</Prefix></CommonPrefixes>" +
                        "<CommonPrefixes><Prefix>photos/2016+summer/</Prefix></CommonPrefixes>"
                )
            }
            val logger = RecordingLogger()
            val client = testClient(engine = engine, logger = logger)
            val options = S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude() }

            // When
            val page = client.list(S3Path.fromString("photos/"), options).shouldBeSuccess().data

            // Then: the items have the decoded keys, the sizes as Longs, the dates and the ETags with their quotes,
            // and no content type, metadata or version ID; the excluded subpaths are the two prefixes in full,
            // decoded, in S3's order; the next token is NextContinuationToken, not the one S3 echoes; a success logs
            // nothing
            page shouldBe S3ListResult(
                items = listOf(
                    S3Item(
                        path = "photos/a b.jpg",
                        size = 5_497_558_138_880,
                        lastModified = Instant.fromEpochSeconds(1_445_412_480),
                        eTag = "\"3858f62230ac3c915f300c664312c11f-9\""
                    ),
                    S3Item(
                        path = "photos/c.txt",
                        size = 0,
                        lastModified = Instant.fromEpochSeconds(1_709_251_199),
                        eTag = "\"d41d8cd98f00b204e9800998ecf8427e\""
                    )
                ),
                excludedSubpaths = listOf("photos/2015/", "photos/2016 summer/"),
                nextToken = "token-2"
            )
            page.hasNextPage shouldBe true
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `keys and prefixes S3 URL-encoded are decoded once, and one with a malformed escape is kept as sent`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering with a url-encoded page whose keys, and common prefixes, are each of these values
            val table = listOf(
                // A space as S3 writes it, and percent-encoded; a plus.
                "a+b" to "a b",
                "a%20b" to "a b",
                "a%2Bb" to "a+b",
                // Characters XML 1.0 can't carry, and CR and LF, which an XML parser would make one LF.
                "a%01b%1Fc" to "a\u0001b\u001Fc",
                "a%0D%0Ab%0Dc" to "a\r\nb\rc",
                // UTF-8 of 2 and 4 bytes; a percent sign, decoded once only; a slash and XML's own specials.
                "caf%C3%A9%F0%9F%93%B7" to "caf\u00E9\uD83D\uDCF7",
                "100%25" to "100%",
                "%2541" to "%41",
                "a%2Fb%26c%3Cd" to "a/b&c<d",
                // A byte that isn't UTF-8 becomes U+FFFD, as botocore's decoder gives too.
                "a%FFb" to "a\uFFFDb",
                // Malformed escapes: the whole value is kept, its "+" included.
                "100%" to "100%",
                "a+b%4" to "a+b%4",
                "a+b%zz" to "a+b%zz",
                "a+b%-1" to "a+b%-1"
            )
            val engine = CapturingHttpEngine {
                listResponse(
                    "<EncodingType>url</EncodingType><IsTruncated>false</IsTruncated>" +
                        table.joinToString("") { "<Contents><Key>photos/${it.first}</Key></Contents>" } +
                        table.joinToString("") {
                            "<CommonPrefixes><Prefix>photos/${it.first}/</Prefix></CommonPrefixes>"
                        }
                )
            }
            val client = testClient(engine = engine)

            // When
            val page = client.list(S3Path.fromString("photos/")).shouldBeSuccess().data

            // Then: each key and each prefix is its value decoded, or kept as sent
            page.items.map { it.path } shouldBe table.map { "photos/${it.second}" }
            page.excludedSubpaths shouldBe table.map { "photos/${it.second}/" }
        }

    @Test
    fun `a server that ignores encoding-type gets its keys and prefixes back as it sent them`() =
        runTest(timeout = 10.seconds) {
            // Given: a server answering with keys and a prefix that hold "+" and "%20", and no EncodingType, as one
            // that ignores the parameter does; then with an EncodingType other than url
            val elements = "<IsTruncated>false</IsTruncated><Contents><Key>photos/a+b%20c.jpg</Key></Contents>" +
                "<CommonPrefixes><Prefix>photos/x+y%20z/</Prefix></CommonPrefixes>"
            listOf(elements, "<EncodingType>base64</EncodingType>$elements").forEach { body ->
                val client = testClient(engine = CapturingHttpEngine { listResponse(body) })

                // When
                val page = client.list(S3Path.fromString("photos/")).shouldBeSuccess().data

                // Then: nothing is decoded, as botocore decodes only when the response says url
                withClue(body) {
                    page.items shouldBe listOf(S3Item("photos/a+b%20c.jpg"))
                    page.excludedSubpaths shouldBe listOf("photos/x+y%20z/")
                }
            }
        }

    @Test
    fun `a key with U+0001 is listable url-encoded, and, unlike in Swift, as an XML character reference too`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering with a url-encoded key that holds U+0001; then a server that ignores encoding-type,
            // sending that key as a character reference, which XML 1.0 forbids, and a key with a raw CR LF, which an
            // XML 1.0 parser would turn into one LF
            val encoded = testClient(
                engine = CapturingHttpEngine {
                    listResponse(
                        "<EncodingType>url</EncodingType><IsTruncated>false</IsTruncated>" +
                            "<Contents><Key>photos/a%01.jpg</Key><Size>3</Size></Contents>"
                    )
                }
            )
            val raw = testClient(
                engine = CapturingHttpEngine {
                    listResponse(
                        "<IsTruncated>false</IsTruncated><Contents><Key>photos/a&#x1;.jpg</Key></Contents>" +
                            "<Contents><Key>photos/b\r\nc.jpg</Key></Contents>"
                    )
                }
            )

            // When
            val page = encoded.list(S3Path.fromString("photos/")).shouldBeSuccess().data
            val unencoded = raw.list(S3Path.fromString("photos/")).shouldBeSuccess().data

            // Then: the encoded key is listed as it is; and the SDK's XML parser, more lenient than Swift's, which
            // can't read such a page, reads the reference as U+0001 and keeps CR LF as it is
            page.items shouldBe listOf(S3Item("photos/a\u0001.jpg", size = 3))
            unencoded.items shouldBe listOf(S3Item("photos/a\u0001.jpg"), S3Item("photos/b\r\nc.jpg"))
        }

    @Test
    fun `excluded subpaths are the common prefixes, in full and in S3's order, and one without a prefix is skipped`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose ListObjectsV2 output is replaced by one with three common prefixes out of key
            // order, one of them without a prefix, and no objects
            val recorder = OperationRecorder(
                output = ListObjectsV2Response {
                    commonPrefixes = listOf(
                        CommonPrefix { prefix = "photos/2016-" },
                        CommonPrefix { },
                        CommonPrefix { prefix = "photos/2015-" }
                    )
                }
            )
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = emptyPages()
            )
            val options = S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("-") }

            // When
            val page = client.list(S3Path.fromString("photos/"), options).shouldBeSuccess().data

            // Then: the two prefixes, as V2 and Swift give them
            page shouldBe S3ListResult(emptyList(), listOf("photos/2016-", "photos/2015-"), null)
        }

    @Test
    fun `the next token is S3's NextContinuationToken, never decoded, and passed back it reads the next page`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering a request without a token with a truncated, url-encoded first page whose
            // NextContinuationToken holds "+", "/" and "=", and a request with it with a last page that echoes it
            val engine = CapturingHttpEngine { request ->
                if (request.query.none { it.first == "continuation-token" }) {
                    listResponse(
                        "<EncodingType>url</EncodingType><IsTruncated>true</IsTruncated>" +
                            "<NextContinuationToken>$token</NextContinuationToken>" +
                            "<Contents><Key>photos/a.jpg</Key></Contents>"
                    )
                } else {
                    listResponse(
                        "<EncodingType>url</EncodingType><IsTruncated>false</IsTruncated>" +
                            "<ContinuationToken>$token</ContinuationToken><Contents><Key>photos/b.jpg</Key></Contents>"
                    )
                }
            }
            val client = testClient(engine = engine)
            val path = S3Path.fromString("photos/")

            // When: the first page, then the page its nextToken names
            val first = client.list(path, S3ListOptions { pageSize = 1 }).shouldBeSuccess().data
            val second = client.list(
                path,
                S3ListOptions {
                    pageSize = 1
                    nextToken = first.nextToken
                }
            ).shouldBeSuccess().data

            // Then: the first page has its object and the token exactly, its "+" not a space; the second has its
            // object and no next token; the second request sent the token, percent-encoded
            first shouldBe S3ListResult(listOf(S3Item("photos/a.jpg")), emptyList(), token)
            first.hasNextPage shouldBe true
            second shouldBe S3ListResult(listOf(S3Item("photos/b.jpg")), emptyList(), null)
            second.hasNextPage shouldBe false
            engine.requests.map { request -> request.query.find { it.first == "continuation-token" }?.second } shouldBe
                listOf(null, "1ueGcxLPRx1Tr%2BXYExHnhbYLgveDs2J%2Fwm36Hy4vbOwM%3D")
        }

    @Test
    fun `an empty next token is none, and a page marked truncated without a token is an unknown error`() =
        runTest(timeout = 10.seconds) {
            // Given: pages with an object, marked truncated or not, or neither, with a token, an empty one, written
            // both ways, or none
            val tokens = listOf(
                "<IsTruncated>false</IsTruncated><NextContinuationToken/>" to null,
                "<IsTruncated>false</IsTruncated><NextContinuationToken></NextContinuationToken>" to null,
                "" to null,
                "<IsTruncated>true</IsTruncated><NextContinuationToken>token-2</NextContinuationToken>" to "token-2",
                "<IsTruncated>false</IsTruncated><NextContinuationToken>token-2</NextContinuationToken>" to "token-2"
            )
            val truncatedWithoutToken = listOf(
                "<IsTruncated>true</IsTruncated>",
                "<IsTruncated>true</IsTruncated><NextContinuationToken/>",
                "<IsTruncated>true</IsTruncated><NextContinuationToken></NextContinuationToken>"
            )
            val contents = "<Contents><Key>photos/a.jpg</Key></Contents>"

            tokens.forEach { (elements, expected) ->
                val client = testClient(engine = CapturingHttpEngine { listResponse(elements + contents) })

                // When
                val page = client.list(S3Path.fromString("photos/")).shouldBeSuccess().data

                // Then: the token S3 sent, as the SDK's paginator follows it, an empty one being none
                withClue(elements) {
                    page shouldBe S3ListResult(listOf(S3Item("photos/a.jpg")), emptyList(), expected)
                    page.hasNextPage shouldBe (expected != null)
                }
            }
            truncatedWithoutToken.forEach { elements ->
                val engine = CapturingHttpEngine { listResponse(elements + contents) }
                val logger = RecordingLogger()

                // When
                val error = testClient(engine = engine, logger = logger).list(S3Path.fromString("photos/"))
                    .shouldBeFailure().error

                // Then: unknown, with nothing underneath, after one request, since a hasNextPage of false would end
                // the caller's paging early; made after the request, it logs nothing
                withClue(elements) {
                    error shouldMatch Expected(
                        AmplifyS3UnknownException::class,
                        "S3's list response is marked truncated but has no continuation token.",
                        "Retry the operation; if it fails the same way, check any endpoint set in configureClient, " +
                            "since S3 sends a continuation token with every truncated page."
                    )
                    error.cause.shouldBeNull()
                    engine.requests.size shouldBe 1
                    logger.messages.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `an object without a key, or with an empty one, is an unknown error`() = runTest(timeout = 10.seconds) {
        // Given: S3 answering with an object that has a key, then one that has only a size and an ETag, or those and
        // an empty key, written both ways, which the SDK reads as ""
        listOf("", "<Key/>", "<Key></Key>").forEach { key ->
            val engine = CapturingHttpEngine {
                listResponse(
                    "<IsTruncated>false</IsTruncated><Contents><Key>photos/a.jpg</Key></Contents><Contents>$key" +
                        "<ETag>&quot;d41d8cd98f00b204e9800998ecf8427e&quot;</ETag><Size>3</Size></Contents>"
                )
            }
            val logger = RecordingLogger()

            // When
            val error = testClient(engine = engine, logger = logger).list(S3Path.fromString("photos/"))
                .shouldBeFailure().error

            // Then: unknown, since no item could name the object, with nothing underneath, after one request; made
            // after the request, it logs nothing
            withClue("Key element \"$key\"") {
                error shouldMatch Expected(
                    AmplifyS3UnknownException::class,
                    "S3's list response has an object without a key.",
                    "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since " +
                        "S3 sends every object's key."
                )
                error.cause.shouldBeNull()
                engine.requests.size shouldBe 1
                logger.messages.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `a missing object field is null, and one the SDK can't parse fails the page`() = runTest(timeout = 10.seconds) {
        // Given: S3 answering with an object that has only its key; then with a Size and a LastModified the SDK's
        // deserializer can't parse, which Swift's turns into nil fields
        val client = testClient(
            engine = CapturingHttpEngine {
                listResponse("<IsTruncated>false</IsTruncated><Contents><Key>a.txt</Key></Contents>")
            }
        )
        val unparseable = listOf("<Size>twelve</Size>", "<LastModified>yesterday</LastModified>")

        // When / Then: the first item has only its path
        client.list(S3Path.fromString("a")).shouldBeSuccess().data.items shouldBe listOf(S3Item("a.txt"))

        // and each unparseable field makes the page unreadable, after one request
        unparseable.forEach { field ->
            val engine = CapturingHttpEngine {
                listResponse("<IsTruncated>false</IsTruncated><Contents><Key>b.txt</Key>$field</Contents>")
            }
            val error = testClient(engine = engine).list(S3Path.fromString("b")).shouldBeFailure().error
            withClue(field) {
                error shouldMatch Expected(
                    AmplifyS3UnknownException::class,
                    "S3's response could not be read.",
                    "This is usually temporary. Retry the operation later."
                )
                error.cause.shouldBeInstanceOf<RedactedCause>()
                engine.requests.size shouldBe 1
            }
        }
    }

    @Test
    fun `invalid options, prefixes and buckets send nothing, checked as delimiter, page size, bucket, then prefix`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine
            // records requests
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = CapturingHttpEngine()
            val client = testClient(
                configuration,
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine = engine,
                credentials = credentials
            )
            val photos = S3Path.fromString("photos/")
            val identityPath = S3Path.fromIdentityId { "private/$it/" }
            val videos = S3Bucket.fromOutputs("videos")
            val emptyDelimiter = Expected(
                AmplifyS3ValidationException::class,
                "The delimiter is empty.",
                "Pass a delimiter such as \"/\", or use S3SubpathStrategy.Include."
            )
            // The first half of an emoji, as cutting a string inside it leaves; the SDK would send it as "?".
            val halfEmoji = S3SubpathStrategy.Exclude("\uD83D")
            val unpairedDelimiter = Expected(
                AmplifyS3ValidationException::class,
                "The delimiter has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
                "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK would send " +
                    "it as \"?\", so S3 would group keys at another delimiter."
            )
            fun invalidPageSize(value: Int) = Expected(
                AmplifyS3ValidationException::class,
                "pageSize is $value; it must be at least 1.",
                "Pass the most entries a page can hold, such as 1000, the most S3 returns on one page."
            )
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            val cases = listOf(
                Triple(photos, S3ListOptions { pageSize = 0 }, invalidPageSize(0)),
                Triple(photos, S3ListOptions { pageSize = -1 }, invalidPageSize(-1)),
                Triple(photos, S3ListOptions { pageSize = Int.MIN_VALUE }, invalidPageSize(Int.MIN_VALUE)),
                Triple(photos, S3ListOptions { subpathStrategy = S3SubpathStrategy.Exclude("") }, emptyDelimiter),
                Triple(photos, S3ListOptions { subpathStrategy = halfEmoji }, unpairedDelimiter),
                Triple(
                    S3Path.fromString(""),
                    S3ListOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is empty.",
                        "Pass a key prefix, such as \"public/\". To list the whole bucket, use s3Client."
                    )
                ),
                Triple(
                    S3Path.fromString("/photos/"),
                    S3ListOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path starts with \"/\".",
                        "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                            "different keys."
                    )
                ),
                Triple(
                    S3Path.fromString("a".repeat(1_025)),
                    S3ListOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is 1025 bytes long in UTF-8; S3 keys are at most 1024 bytes.",
                        "Use a shorter path."
                    )
                ),
                Triple(photos, S3ListOptions { bucket = videos }, unknownName),
                Triple(
                    identityPath,
                    S3ListOptions {
                        subpathStrategy = S3SubpathStrategy.Exclude("")
                        pageSize = 0
                        bucket = videos
                    },
                    emptyDelimiter
                ),
                Triple(
                    identityPath,
                    S3ListOptions {
                        subpathStrategy = halfEmoji
                        pageSize = 0
                        bucket = videos
                    },
                    unpairedDelimiter
                ),
                Triple(
                    identityPath,
                    S3ListOptions {
                        pageSize = 0
                        bucket = videos
                    },
                    invalidPageSize(0)
                ),
                Triple(identityPath, S3ListOptions { bucket = videos }, unknownName),
                Triple(S3Path.fromString(""), S3ListOptions { bucket = videos }, unknownName)
            )

            cases.forEachIndexed { index, (path, options, expected) ->
                // When
                val error = client.list(path, options).shouldBeFailure().error

                // Then: the first failing check's error, with nothing underneath
                withClue("case $index") {
                    error shouldMatch expected
                    error.cause.shouldBeNull()
                }
            }

            // and nothing was sent, no credentials were asked for, and the identity ID provider was never asked
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a prefix's dot segments are sent as they are, since a query value is never resolved`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests, and prefixes with "." and ".." segments, which a key may
            // not have, among them one an identity path builds
            val engine = emptyPages()
            val client = testClient(
                options = AmplifyS3ClientOptions { identityIdProvider = IdentityIdProvider { "us-east-1:identity-1" } },
                engine = engine
            )
            val sent = linkedMapOf(
                S3Path.fromString("photos/.") to "photos%2F.",
                S3Path.fromString("photos/..") to "photos%2F..",
                S3Path.fromString("photos/./") to "photos%2F.%2F",
                S3Path.fromString("a/../b/") to "a%2F..%2Fb%2F",
                S3Path.fromString(".") to ".",
                S3Path.fromString("..") to "..",
                S3Path.fromIdentityId { "private/$it/../" } to "private%2Fus-east-1%3Aidentity-1%2F..%2F"
            )

            // When
            sent.keys.forEach { client.list(it).shouldBeSuccess() }

            // Then: each request is a GET of "/", with the prefix in the query, its "/" escaped; OkHttp resolves dot
            // segments only in a path (HttpUrl.kt:1470-1487), so S3 gets the prefix as given
            engine.requests.map { it.url.path.encoded } shouldBe List(sent.size) { "/" }
            engine.requests.map { request -> request.query.single { it.first == "prefix" }.second } shouldBe
                sent.values.toList()
        }

    @Test
    fun `a missing bucket is a not-found error, and neither the error nor the log holds the prefix`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering with 404 NoSuchBucket, whose message holds the prefix, which holds an identity ID
            val prefix = "private/us-east-1:abcd/secret/"
            val engine = CapturingHttpEngine {
                s3Response(
                    404,
                    s3ErrorXml("NoSuchBucket", "The specified bucket does not exist, so $prefix can't list")
                )
            }
            val logger = RecordingLogger()
            val client = testClient(engine = engine, logger = logger)

            // When
            val error = client.list(S3Path.fromString(prefix)).shouldBeFailure().error

            // Then: not found, saying the bucket doesn't exist, with status 404 and the code, after one request; one
            // debug line with the subtype, status, code and request ID; no text and no log line holds the prefix
            error shouldMatch Expected(
                AmplifyS3NotFoundException::class,
                "The bucket does not exist. S3 returned HTTP 404 NoSuchBucket.",
                "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in " +
                    "the options.",
                statusCode = 404,
                s3ErrorCode = "NoSuchBucket"
            )
            engine.requests.size shouldBe 1
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not list the objects: AmplifyS3NotFoundException, HTTP 404 NoSuchBucket, " +
                    "request REQXML, cause aws.sdk.kotlin.services.s3.model.NoSuchBucket."
            )
            error.shouldNotShow(prefix)
        }

    @Test
    fun `an identity path is listed with the identity ID in its prefix, asking the provider once per call`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose identity ID provider counts its calls
            val identityCalls = AtomicInteger()
            val recorder = OperationRecorder(output = ListObjectsV2Response { })
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                    configureClient { interceptors += recorder }
                },
                engine = emptyPages()
            )
            val path = S3Path.fromIdentityId { "private/$it/" }

            // When: the path is listed twice
            client.list(path).shouldBeSuccess()
            client.list(path).shouldBeSuccess()

            // Then: both requests have the prefix with the identity ID, and the provider was asked once per call
            val prefix = "private/us-east-1:identity-1/"
            recorder.operations.map { (it.second as ListObjectsV2Request).prefix } shouldBe listOf(prefix, prefix)
            identityCalls.get() shouldBe 2
        }

    @Test
    fun `the bucket option picks the bucket the request names and the region it goes to`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose default bucket is in us-east-1, with "archive" in eu-west-1
            val engine = emptyPages()
            val client = testClient(configuration, engine = engine)
            val cases = listOf(
                S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "ap-south-1")) to "ap-south-1",
                S3Bucket.fromOutputs("archive") to "eu-west-1",
                null to "us-east-1"
            )

            // When: one prefix is listed in each bucket
            cases.forEach { (bucket, _) ->
                client.list(S3Path.fromString("photos/"), S3ListOptions { this.bucket = bucket }).shouldBeSuccess()
            }

            // Then: each list goes to its bucket's host in its region, signed for that region
            engine.requests.map { it.host } shouldBe listOf(
                "my-photos.s3.ap-south-1.amazonaws.com",
                "my-archive.s3.eu-west-1.amazonaws.com",
                "my-app-bucket.s3.us-east-1.amazonaws.com"
            )
            engine.requests.zip(cases).forEach { (request, case) ->
                withClue(case) { request.authorization shouldContain "/${case.second}/s3/aws4_request" }
            }
        }

    @Test
    fun `the list never uses S3 Transfer Acceleration, nor its bucket-name check`() = runTest(timeout = 10.seconds) {
        // Given: two clients with useAccelerateEndpoint on, the second with a dotted default bucket, which an
        // accelerated request refuses
        val engine = emptyPages()
        val options = AmplifyS3ClientOptions { useAccelerateEndpoint = true }
        val plain = testClient(options = options, engine = engine)
        val dotted = testClient(configuration.copy(bucket = "my.app.bucket"), options = options, engine = engine)

        // When
        plain.list(S3Path.fromString("photos/")).shouldBeSuccess()
        dotted.list(S3Path.fromString("photos/")).shouldBeSuccess()

        // Then: both go to the regional host, the dotted bucket path-style, as an unaccelerated request does
        engine.requests.map { it.url.toString().substringBefore('?') } shouldBe listOf(
            "https://my-app-bucket.s3.us-east-1.amazonaws.com/",
            "https://s3.us-east-1.amazonaws.com/my.app.bucket/"
        )
    }

    @Test
    fun `a cancelled caller gets its CancellationException, not a page, even when S3 answers after the cancel`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine holds
            // the first request it gets until it is cancelled, and the next at a gate that ignores cancellation,
            // then answers with a page
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val reached = CompletableDeferred<Unit>()
            val gate = CancellationGate()
            val engine = CapturingHttpEngine {
                if (!reached.isCompleted) {
                    reached.complete(Unit)
                    awaitCancellation()
                }
                gate.pass()
                listResponse("<IsTruncated>false</IsTruncated><Contents><Key>photos/a.jpg</Key></Contents>")
            }
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine = engine,
                credentials = credentials
            )
            val paths = listOf(S3Path.fromString("photos/"), S3Path.fromIdentityId { "private/$it/" })

            // When: each path is listed by a caller cancelled before it calls; then one by a caller cancelled while
            // S3 holds its request; then one by a caller cancelled before S3 answers anyway
            val before = paths.map { path -> inCancelledCaller { client.list(path) } }
            var during: Any? = null
            val caller = launch {
                during = try {
                    client.list(S3Path.fromString("photos/"))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val answered = gate.endWhenCancelled(this) { client.list(S3Path.fromString("photos/")) }

            // Then: each caller got a CancellationException rather than a result, the last too, unlike Swift's,
            // which returns the page; the first two sent nothing and asked neither provider, and the others sent
            // one request each
            before.forEach { it.shouldBeInstanceOf<CancellationException>() }
            during.shouldBeInstanceOf<CancellationException>()
            answered.shouldBeInstanceOf<CancellationException>()
            engine.requests.size shouldBe 2
            credentials.calls shouldBe 2
            identityCalls.get() shouldBe 0
        }
}
