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

import aws.sdk.kotlin.services.s3.model.EncodingType
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Request
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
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

/**
 * listAll through a real SDK client whose HTTP engine records each request and answers it with the next scripted
 * page; needs Robolectric. Each page is list's, so ListTest covers the mapping of one page.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class ListAllTest {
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

    private val repeatedToken = Expected(
        AmplifyS3UnknownException::class,
        "S3's list response repeats a continuation token from an earlier page.",
        "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 never " +
            "sends the same continuation token twice in one listing."
    )

    private val truncatedWithoutToken = Expected(
        AmplifyS3UnknownException::class,
        "S3's list response is marked truncated but has no continuation token.",
        "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 sends a " +
            "continuation token with every truncated page."
    )

    // A 200 ListObjectsV2 response whose ListBucketResult holds [elements], as S3 sends it.
    private fun listResponse(elements: String): HttpResponse = s3Response(
        200,
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ListBucketResult " +
            "xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">$elements</ListBucketResult>"
    )

    // A url-encoded page's elements: an object for each of [keys], a common prefix for each of [prefixes], and [next]
    // as its token; marked truncated when it has one, unless [truncated] says otherwise.
    private fun page(
        vararg keys: String,
        prefixes: List<String> = emptyList(),
        next: String? = null,
        truncated: Boolean = next != null
    ): String = "<EncodingType>url</EncodingType><IsTruncated>$truncated</IsTruncated>" +
        next?.let { "<NextContinuationToken>$it</NextContinuationToken>" }.orEmpty() +
        keys.joinToString("") { "<Contents><Key>$it</Key></Contents>" } +
        prefixes.joinToString("") { "<CommonPrefixes><Prefix>$it</Prefix></CommonPrefixes>" }

    // An engine that answers its requests in turn with list responses holding [pages]; a request beyond them fails the
    // test, so a listing that should have stopped can't run on.
    private fun pagedEngine(vararg pages: String): CapturingHttpEngine {
        val calls = AtomicInteger()
        return CapturingHttpEngine {
            val index = calls.getAndIncrement()
            listResponse(pages.getOrNull(index) ?: throw AssertionError("Request ${index + 1} has no page."))
        }
    }

    // The request's query as sent, still percent-encoded, in order.
    private val HttpRequest.query: List<Pair<String, String>>
        get() = URL(url.toString()).queryParameters

    // Each request's continuation token as sent, still percent-encoded; null for none.
    private val CapturingHttpEngine.tokens: List<String?>
        get() = requests.map { request -> request.query.find { it.first == "continuation-token" }?.second }

    // The ListObjectsV2 input listAll sends for "photos/" in the default bucket: the url encoding type, no max-keys,
    // and [token] and [delimiter].
    private fun expectedInput(token: String?, delimiter: String? = null) = ListObjectsV2Request {
        bucket = "my-app-bucket"
        prefix = "photos/"
        this.delimiter = delimiter
        continuationToken = token
        encodingType = EncodingType.Url
    }

    @Test
    fun `listAll reads every page with the token of the page before, and returns their objects in the pages' order`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose engine answers with three pages: two
            // objects, the first with every field a list gives, and the token "token-2"; one object and "token-3";
            // and one object without a token
            val recorder = OperationRecorder()
            val engine = pagedEngine(
                "<EncodingType>url</EncodingType><IsTruncated>true</IsTruncated>" +
                    "<NextContinuationToken>token-2</NextContinuationToken>" +
                    "<Contents><Key>photos/a.jpg</Key><LastModified>2015-10-21T07:28:00.000Z</LastModified>" +
                    "<ETag>&quot;d41d8cd98f00b204e9800998ecf8427e&quot;</ETag><Size>3</Size></Contents>" +
                    "<Contents><Key>photos/b.jpg</Key></Contents>",
                page("photos/c.jpg", next = "token-3"),
                page("photos/d.jpg")
            )
            val logger = RecordingLogger()
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine,
                logger = logger
            )

            // When
            val result = client.listAll(S3Path.fromString("photos/")).shouldBeSuccess().data

            // Then: three ListObjectsV2 for the default bucket and the prefix, with the url encoding type and neither
            // max-keys nor a delimiter, the first without a token and each other with the token of the page before;
            // the four objects in the pages' order, each as list gives it, and no excluded subpaths; a success logs
            // nothing
            recorder.operations shouldBe listOf(null, "token-2", "token-3").map { "ListObjectsV2" to expectedInput(it) }
            result shouldBe S3ListAllResult(
                items = listOf(
                    S3Item(
                        path = "photos/a.jpg",
                        size = 3,
                        lastModified = Instant.fromEpochSeconds(1_445_412_480),
                        eTag = "\"d41d8cd98f00b204e9800998ecf8427e\""
                    ),
                    S3Item("photos/b.jpg"),
                    S3Item("photos/c.jpg"),
                    S3Item("photos/d.jpg")
                ),
                excludedSubpaths = emptyList()
            )
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `with Exclude every page sends the delimiter, and every page's objects and subpaths are appended as sent`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and three url-encoded pages out of key order, as a
            // directory bucket may send them: an object and a common prefix, with a token; two common prefixes, the
            // first page's among them, and no object, with a token; and an object and a common prefix without a
            // Prefix, without a token
            val recorder = OperationRecorder()
            val engine = pagedEngine(
                page("photos/z+z.jpg", prefixes = listOf("photos/2017/"), next = "token-2"),
                page(prefixes = listOf("photos/2015%20summer/", "photos/2017/"), next = "token-3"),
                page("photos/a.jpg") + "<CommonPrefixes></CommonPrefixes>"
            )
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine
            )
            val options = S3ListAllOptions { subpathStrategy = S3SubpathStrategy.Exclude() }

            // When
            val result = client.listAll(S3Path.fromString("photos/"), options).shouldBeSuccess().data

            // Then: each request sends "/" and the token of the page before; the result has the two objects and the
            // three prefixes in the pages' order, decoded as list decodes them, neither sorted nor de-duplicated, and
            // the common prefix without a Prefix is skipped, as in list
            recorder.operations shouldBe listOf(null, "token-2", "token-3").map {
                "ListObjectsV2" to expectedInput(it, delimiter = "/")
            }
            result shouldBe S3ListAllResult(
                items = listOf(S3Item("photos/z z.jpg"), S3Item("photos/a.jpg")),
                excludedSubpaths = listOf("photos/2017/", "photos/2015 summer/", "photos/2017/")
            )
        }

    @Test
    fun `a later page marked truncated without a token fails the listing, though the pages before it were read`() =
        runTest(timeout = 10.seconds) {
            // Given: a first page with an object and a token, then one with an object, marked truncated, with no
            // token or an empty one, written both ways
            listOf(
                "",
                "<NextContinuationToken/>",
                "<NextContinuationToken></NextContinuationToken>"
            ).forEach { element ->
                val engine = pagedEngine(
                    page("photos/a.jpg", next = "token-2"),
                    "<IsTruncated>true</IsTruncated>$element<Contents><Key>photos/b.jpg</Key></Contents>"
                )
                val logger = RecordingLogger()

                // When
                val error = testClient(engine = engine, logger = logger).listAll(S3Path.fromString("photos/"))
                    .shouldBeFailure().error

                // Then: list's unknown error, with nothing underneath, after two requests, rather than a listing that
                // ends early in silence; made after the request, it logs nothing
                withClue("Token element \"$element\"") {
                    error shouldMatch truncatedWithoutToken
                    error.cause.shouldBeNull()
                    engine.requests.size shouldBe 2
                    logger.messages.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `an empty token or none ends the listing, and any other is followed, even on a page not marked truncated`() =
        runTest(timeout = 10.seconds) {
            // Given: a first page with an object, not marked truncated, with an empty token written both ways, or no
            // token, or neither element
            val lastPages = listOf(
                "<IsTruncated>false</IsTruncated><NextContinuationToken/>",
                "<IsTruncated>false</IsTruncated><NextContinuationToken></NextContinuationToken>",
                "<IsTruncated>false</IsTruncated>",
                ""
            )
            lastPages.forEach { elements ->
                val engine = pagedEngine("$elements<Contents><Key>photos/a.jpg</Key></Contents>")

                // When
                val result = testClient(engine = engine).listAll(S3Path.fromString("photos/")).shouldBeSuccess().data

                // Then: it is the last page, after one request
                withClue(elements) {
                    result shouldBe S3ListAllResult(listOf(S3Item("photos/a.jpg")), emptyList())
                    engine.requests.size shouldBe 1
                }
            }

            // and a first page not marked truncated with the token "token-2", then a last page
            val engine = pagedEngine(page("photos/a.jpg", next = "token-2", truncated = false), page("photos/b.jpg"))

            // When
            val result = testClient(engine = engine).listAll(S3Path.fromString("photos/")).shouldBeSuccess().data

            // Then: the token is followed, as the SDK's paginator and list's nextToken follow it
            result shouldBe S3ListAllResult(listOf(S3Item("photos/a.jpg"), S3Item("photos/b.jpg")), emptyList())
            engine.tokens shouldBe listOf(null, "token-2")
        }

    @Test
    fun `the pages are GETs of the bucket with ListObjectsV2's query and no max-keys, each later one with the token`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the first request with a page that has an object, a common prefix and a token that
            // holds "+", "/" and "=", and the second with a page that has an object and no token
            val engine = pagedEngine(
                page("photos/a+b/1.jpg", prefixes = listOf("photos/a+b/2024/"), next = token),
                page("photos/a+b/2.jpg")
            )
            val client = testClient(engine = engine)
            val options = S3ListAllOptions { subpathStrategy = S3SubpathStrategy.Exclude() }

            // When
            val result = client.listAll(S3Path.fromString("photos/a b/"), options).shouldBeSuccess().data

            // Then: both are GETs of "/" on the default bucket's regional host, signed for us-east-1, with list-type 2,
            // the delimiter, encoding-type url and the prefix, but no max-keys; the second also has the token,
            // percent-encoded by the SDK, so its "+" isn't read as a space; the result has both objects and the prefix
            val host = "https://my-app-bucket.s3.us-east-1.amazonaws.com/"
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.GET to "$host?list-type=2&delimiter=%2F&encoding-type=url&prefix=photos%2Fa%20b%2F",
                HttpMethod.GET to
                    "$host?list-type=2&continuation-token=1ueGcxLPRx1Tr%2BXYExHnhbYLgveDs2J%2Fwm36Hy4vbOwM%3D" +
                    "&delimiter=%2F&encoding-type=url&prefix=photos%2Fa%20b%2F"
            )
            engine.requests.forEach { it.authorization shouldContain "/us-east-1/s3/aws4_request" }
            result shouldBe S3ListAllResult(
                items = listOf(S3Item("photos/a b/1.jpg"), S3Item("photos/a b/2.jpg")),
                excludedSubpaths = listOf("photos/a b/2024/")
            )
        }

    @Test
    fun `every page goes to the bucket the option names, in its region, and never to the accelerate endpoint`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on and a buckets entry "archive" in eu-west-1, whose engine
            // answers with a page that has a token, then with a last page
            val engine = pagedEngine(page(next = "token-2"), page())
            val client = testClient(
                configuration,
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            )
            val options = S3ListAllOptions { bucket = S3Bucket.fromOutputs("archive") }

            // When
            client.listAll(S3Path.fromString("photos/"), options).shouldBeSuccess()

            // Then: both pages go to the archive bucket's regional host in eu-west-1, each signed for eu-west-1
            engine.requests.map { it.host } shouldBe List(2) { "my-archive.s3.eu-west-1.amazonaws.com" }
            engine.requests.forEach { it.authorization shouldContain "/eu-west-1/s3/aws4_request" }
        }

    @Test
    fun `the pages never use S3 Transfer Acceleration, nor its bucket-name check`() = runTest(timeout = 10.seconds) {
        // Given: a client with useAccelerateEndpoint on and a dotted default bucket, which an accelerated request
        // refuses, whose engine answers with a page that has a token, then with a last page
        val engine = pagedEngine(page(next = "token-2"), page())
        val client = testClient(
            configuration.copy(bucket = "my.app.bucket"),
            options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
            engine = engine
        )

        // When
        client.listAll(S3Path.fromString("photos/")).shouldBeSuccess()

        // Then: both pages go to the regional host, the dotted bucket path-style, as an unaccelerated request does
        engine.requests.map { it.url.toString().substringBefore('?') } shouldBe
            List(2) { "https://s3.us-east-1.amazonaws.com/my.app.bucket/" }
    }

    @Test
    fun `a later page's failure fails the listing, with no pages returned and no prefix in the error or the log`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the first request with a page that has an object and a token, and the second with
            // 503 SlowDown, whose message holds the prefix, which holds an identity ID, on a client whose SDK calls
            // never retry
            val prefix = "private/us-east-1:abcd/secret/"
            val calls = AtomicInteger()
            val engine = CapturingHttpEngine {
                if (calls.getAndIncrement() == 0) {
                    listResponse(page("${prefix}a.jpg", next = "token-2"))
                } else {
                    s3Response(503, s3ErrorXml("SlowDown", "Please reduce your request rate for $prefix"))
                }
            }
            val logger = RecordingLogger()
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 1 } } },
                engine = engine,
                logger = logger
            )

            // When
            val error = client.listAll(S3Path.fromString(prefix)).shouldBeFailure().error

            // Then: the second page's service error, with its status and code, after two requests, and no listing;
            // one debug line with the subtype, status, code and request ID; no text and no log line holds the prefix
            error shouldMatch Expected(
                AmplifyS3ServiceException::class,
                "S3 could not complete the request. S3 returned HTTP 503 SlowDown.",
                "This is usually temporary. Retry the operation later.",
                statusCode = 503,
                s3ErrorCode = "SlowDown"
            )
            engine.requests.size shouldBe 2
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not list the objects: AmplifyS3ServiceException, HTTP 503 SlowDown, " +
                    "request REQXML, cause aws.sdk.kotlin.services.s3.model.S3Exception."
            )
            listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString(), error.stackTraceToString())
                .forEach { it shouldNotContain prefix }
        }

    @Test
    fun `a token an earlier page sent is an unknown error, from one, two or three pages back`() =
        runTest(timeout = 10.seconds) {
            // Given: pages whose tokens cycle: A then A, the one cycle Swift's check catches; A, B, then A; A, B, C,
            // then B; A, B, C, then A, which a check of only the last two tokens misses; and A, then A on a page not
            // marked truncated, whose token listAll follows too
            val cycles = listOf(
                listOf(page("photos/1.jpg", next = "A"), page("photos/2.jpg", next = "A")) to listOf(null, "A"),
                listOf(page(next = "A"), page(next = "B"), page(next = "A")) to listOf(null, "A", "B"),
                listOf(page(next = "A"), page(next = "B"), page(next = "C"), page(next = "B")) to
                    listOf(null, "A", "B", "C"),
                listOf(page(next = "A"), page(next = "B"), page(next = "C"), page(next = "A")) to
                    listOf(null, "A", "B", "C"),
                listOf(page(next = "A"), page(next = "A", truncated = false)) to listOf(null, "A")
            )

            cycles.forEach { (pages, sent) ->
                val engine = pagedEngine(*pages.toTypedArray())
                val logger = RecordingLogger()

                // When
                val error = testClient(engine = engine, logger = logger).listAll(S3Path.fromString("photos/"))
                    .shouldBeFailure().error

                // Then: unknown, with nothing underneath, at the page that repeats a token, after one request per
                // page, each with the token of the page before, rather than reading on forever; made after the
                // request, it logs nothing
                withClue("Tokens sent $sent") {
                    error shouldMatch repeatedToken
                    error.cause.shouldBeNull()
                    engine.tokens shouldBe sent
                    logger.messages.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `invalid options, prefixes and buckets send nothing, checked as delimiter, bucket, then prefix`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine
            // records requests
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = pagedEngine()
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
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            val cases = listOf(
                Triple(photos, S3ListAllOptions { subpathStrategy = S3SubpathStrategy.Exclude("") }, emptyDelimiter),
                Triple(photos, S3ListAllOptions { subpathStrategy = halfEmoji }, unpairedDelimiter),
                Triple(
                    S3Path.fromString(""),
                    S3ListAllOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is empty.",
                        "Pass a key prefix, such as \"public/\". To list the whole bucket, use s3Client."
                    )
                ),
                Triple(
                    S3Path.fromString("/photos/"),
                    S3ListAllOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path starts with \"/\".",
                        "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                            "different keys."
                    )
                ),
                Triple(
                    S3Path.fromString("a".repeat(1_025)),
                    S3ListAllOptions.defaults(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is 1025 bytes long in UTF-8; S3 keys are at most 1024 bytes.",
                        "Use a shorter path."
                    )
                ),
                Triple(photos, S3ListAllOptions { bucket = videos }, unknownName),
                Triple(
                    identityPath,
                    S3ListAllOptions {
                        subpathStrategy = S3SubpathStrategy.Exclude("")
                        bucket = videos
                    },
                    emptyDelimiter
                ),
                Triple(
                    identityPath,
                    S3ListAllOptions {
                        subpathStrategy = halfEmoji
                        bucket = videos
                    },
                    unpairedDelimiter
                ),
                Triple(identityPath, S3ListAllOptions { bucket = videos }, unknownName),
                Triple(S3Path.fromString(""), S3ListAllOptions { bucket = videos }, unknownName)
            )

            cases.forEachIndexed { index, (path, options, expected) ->
                // When
                val error = client.listAll(path, options).shouldBeFailure().error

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
    fun `an identity path is resolved once for the whole listing, so every page has the identity ID in its prefix`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded and whose identity ID provider counts its calls, and
            // whose engine answers with three pages linked by tokens; and an identity path whose function counts its
            // calls
            val identityCalls = AtomicInteger()
            val functionCalls = AtomicInteger()
            val recorder = OperationRecorder()
            val prefix = "private/us-east-1:identity-1/"
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                    configureClient { interceptors += recorder }
                },
                engine = pagedEngine(
                    page("${prefix}a.jpg", next = "token-2"),
                    page("${prefix}b.jpg", next = "token-3"),
                    page("${prefix}c.jpg")
                )
            )
            val path = S3Path.fromIdentityId {
                functionCalls.incrementAndGet()
                "private/$it/"
            }

            // When
            val result = client.listAll(path).shouldBeSuccess().data

            // Then: the three requests have the prefix with the identity ID, and the provider and the function were
            // each called once
            recorder.operations.map { (it.second as ListObjectsV2Request).prefix } shouldBe List(3) { prefix }
            identityCalls.get() shouldBe 1
            functionCalls.get() shouldBe 1
            result.items.map { it.path } shouldBe listOf("a.jpg", "b.jpg", "c.jpg").map { prefix + it }
        }

    @Test
    fun `a caller cancelled before the call gets its CancellationException, and nothing is sent`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine
            // records requests
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = pagedEngine()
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

            // When: each path is listed by a caller cancelled before it calls
            val outcomes = paths.map { path -> inCancelledCaller { client.listAll(path) } }

            // Then: each gets a CancellationException rather than a result; nothing is sent and neither provider is
            // asked
            outcomes.forEach { it.shouldBeInstanceOf<CancellationException>() }
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a caller cancelled while a page is in flight gets its CancellationException, and no next page is requested`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine holds its first request until it is cancelled; and one whose engine holds
            // it at a gate that ignores cancellation, then answers with a page that has a token
            val reached = CompletableDeferred<Unit>()
            val held = CapturingHttpEngine {
                reached.complete(Unit)
                awaitCancellation()
            }
            val gate = CancellationGate()
            val answered = CapturingHttpEngine {
                gate.pass()
                listResponse(page("photos/a.jpg", next = "token-2"))
            }
            val heldClient = testClient(engine = held)
            val answeredClient = testClient(engine = answered)

            // When: the first client's caller is cancelled while S3 holds its request; the second's while its page
            // is held, so the page arrives after the cancel
            var during: Any? = null
            val caller = launch {
                during = try {
                    heldClient.listAll(S3Path.fromString("photos/"))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val between = gate.endWhenCancelled(this) { answeredClient.listAll(S3Path.fromString("photos/")) }

            // Then: each caller got a CancellationException rather than a result, after one request: the page that
            // arrived after the cancel, and its token, are not followed
            during.shouldBeInstanceOf<CancellationException>()
            between.shouldBeInstanceOf<CancellationException>()
            held.requests.size shouldBe 1
            answered.requests.size shouldBe 1
        }

    @Test
    fun `a caller cancelled while the last page is in flight gets its CancellationException, not the listing`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine answers the first request with a page that has a token, and holds the
            // second, for the last page, at a gate that ignores cancellation, then answers it
            val gate = CancellationGate()
            val calls = AtomicInteger()
            val engine = CapturingHttpEngine {
                if (calls.getAndIncrement() == 0) {
                    listResponse(page("photos/a.jpg", next = "token-2"))
                } else {
                    gate.pass()
                    listResponse(page("photos/b.jpg"))
                }
            }
            val client = testClient(engine = engine)

            // When: the caller is cancelled while the last page is held, so it arrives after the cancel
            val thrown = gate.endWhenCancelled(this) { client.listAll(S3Path.fromString("photos/")) }

            // Then: a CancellationException, as list gives for a page S3 answers after a cancel, rather than the
            // listing Swift returns; both requests were sent
            thrown.shouldBeInstanceOf<CancellationException>()
            engine.tokens shouldBe listOf(null, "token-2")
        }
}
