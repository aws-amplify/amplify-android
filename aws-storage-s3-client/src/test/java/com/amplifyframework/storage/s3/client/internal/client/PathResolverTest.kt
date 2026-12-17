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
package com.amplifyframework.storage.s3.client.internal.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.javaNull
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** How a resolver turns an operation's paths into object keys: Swift's resolver tests, plus the key rules it lacks. */
@OptIn(ExperimentalAmplifyApi::class)
class PathResolverTest {
    private val identityPath = S3Path.fromIdentityId { "private/$it/a.txt" }

    private val emptyPath = AmplifyS3ValidationException(
        "The path is empty.",
        "Pass the object's key, such as \"public/photo.jpg\"."
    )
    private val leadingSlash = AmplifyS3ValidationException(
        "The path starts with \"/\".",
        "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are different keys."
    )
    private val noProvider = AmplifyS3ConfigurationException(
        "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
        "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
    )
    private val providerFailed = AmplifyS3CredentialsException(
        "The identity ID provider could not provide an identity ID.",
        "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw."
    )
    private val emptyIdentityId = AmplifyS3CredentialsException(
        "The identity ID provider returned an empty identity ID.",
        "Check the identityIdProvider passed to AmplifyS3Client; it must return the current identity's ID."
    )
    private val nullIdentityId = AmplifyS3CredentialsException(
        "The identity ID provider returned null.",
        "Check the identityIdProvider passed to AmplifyS3Client; it must return the current identity's ID."
    )
    private val functionFailed = AmplifyS3ValidationException(
        "The function passed to S3Path.fromIdentityId threw an exception.",
        "Check the function passed to S3Path.fromIdentityId; the cause has the class and stack trace of what it threw."
    )
    private val functionReturnedNull = AmplifyS3ValidationException(
        "The function passed to S3Path.fromIdentityId returned null.",
        "Check the function passed to S3Path.fromIdentityId; it must return the object's key."
    )
    private val unpairedSurrogate = AmplifyS3ValidationException(
        "The path has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
        "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK would send it as " +
            "\"?\", so the request would name another key."
    )

    private fun tooLong(bytes: Int) = AmplifyS3ValidationException(
        "The path is $bytes bytes long in UTF-8; S3 keys are at most 1024 bytes.",
        "Use a shorter path."
    )

    private fun dotSegment(segment: String) = AmplifyS3ValidationException(
        "The path has a \"$segment\" segment.",
        "Remove the \".\" and \"..\" segments from the path: this client refuses them in every key, since the HTTP " +
            "client would resolve them in a URL's path."
    )

    // A resolver from the context of a client whose identity ID provider is [provider], as each operation makes one.
    private fun resolver(provider: IdentityIdProvider?) = ServiceContext(mockk(), provider, mockk()).pathResolver()

    // What resolving [path] with [resolver] throws.
    private suspend fun failure(resolver: PathResolver, path: S3Path): AmplifyS3Exception =
        shouldThrow<AmplifyS3Exception> { resolver.key(path) }

    // This error is [expected]'s subtype with its texts, which toString() shows.
    private infix fun AmplifyS3Exception.shouldMatch(expected: AmplifyS3Exception) {
        toString() shouldBe expected.toString()
    }

    @Test
    fun `string paths are used exactly as given, and never ask the provider`() = runTest(timeout = 10.seconds) {
        // Given: a provider that counts its calls, and paths with a directory, surrounding spaces, only a space, a
        // trailing "/", an empty segment and a decomposed accent
        val provider = ScriptedIdentityIdProvider()
        val resolver = resolver(provider)
        val paths = listOf("a.txt", "dir/a.txt", " a.txt ", " ", "dir/", "dir//a.txt", "cafe\u0301.txt")

        // When
        val keys = paths.map { resolver.key(S3Path.fromString(it)) }

        // Then: each key is its string, code unit for code unit, and the provider was never called
        keys shouldBe paths
        provider.calls shouldBe 0
    }

    @Test
    fun `an empty path, or one that starts with a slash, is invalid, with nothing underneath`() =
        runTest(timeout = 10.seconds) {
            // Given: "", and paths that start with "/", one of them followed by a combining accent
            val cases = listOf(
                "" to emptyPath,
                "/a.txt" to leadingSlash,
                "/" to leadingSlash,
                "//a.txt" to leadingSlash,
                "/\u0301a.txt" to leadingSlash
            )

            cases.forEach { (path, expected) ->
                // When
                val error = failure(resolver(null), S3Path.fromString(path))

                // Then
                withClue("\"$path\"") {
                    error shouldMatch expected
                    error.cause.shouldBeNull()
                }
            }
        }

    @Test
    fun `an identity path is built from the provider's identity ID, after one call`() = runTest(timeout = 10.seconds) {
        // Given: a provider that answers "us-east-1:identity-1"
        val provider = ScriptedIdentityIdProvider()

        // When
        val key = resolver(provider).key(identityPath)

        // Then
        key shouldBe "private/us-east-1:identity-1/a.txt"
        provider.calls shouldBe 1
    }

    @Test
    fun `the key an identity path builds is checked as a string path's is`() = runTest(timeout = 10.seconds) {
        // Given: functions that build "", a key that starts with "/", one with an unpaired surrogate, one of 1,025
        // bytes and one with a ".." segment; "private/us-east-1:identity-1/" is 29 bytes
        val cases = listOf(
            S3Path.fromIdentityId { "" } to emptyPath,
            S3Path.fromIdentityId { "/private/$it/a.txt" } to leadingSlash,
            S3Path.fromIdentityId { "private/$it/\uDC00.txt" } to unpairedSurrogate,
            S3Path.fromIdentityId { "private/$it/" + "a".repeat(996) } to tooLong(1_025),
            S3Path.fromIdentityId { "private/$it/../a.txt" } to dotSegment("..")
        )

        cases.forEach { (path, expected) ->
            // When
            val error = failure(resolver(ScriptedIdentityIdProvider()), path)

            // Then
            error shouldMatch expected
        }
    }

    @Test
    fun `a key over 1,024 bytes in UTF-8 is invalid, counted in bytes rather than characters or UTF-16 units`() =
        runTest(timeout = 10.seconds) {
            // Given: keys of exactly 1,024 bytes in 1-, 2-, 3- and 4-byte characters; the same with one byte more, in
            // 1,025, 513, 342 and 513 UTF-16 units; and 257 4-byte characters, 1,028 bytes in 514 units
            val longest = listOf(
                "a".repeat(1_024),
                E_ACUTE.repeat(512),
                EURO.repeat(341) + "a",
                GRINNING_FACE.repeat(256)
            )
            val tooLongKeys = listOf(
                "a".repeat(1_025) to 1_025,
                E_ACUTE.repeat(512) + "a" to 1_025,
                EURO.repeat(341) + E_ACUTE to 1_025,
                GRINNING_FACE.repeat(256) + "a" to 1_025,
                GRINNING_FACE.repeat(257) to 1_028
            )
            val resolver = resolver(null)

            // When / Then: each 1,024-byte key comes back as it is
            longest.forEach { key ->
                withClue("${key.length} UTF-16 units") {
                    key.encodeToByteArray().size shouldBe 1_024
                    resolver.key(S3Path.fromString(key)) shouldBe key
                }
            }

            // and each longer one is invalid, giving its length in bytes, with nothing underneath
            tooLongKeys.forEach { (key, bytes) ->
                withClue("${key.length} UTF-16 units") {
                    val error = failure(resolver, S3Path.fromString(key))
                    error shouldMatch tooLong(bytes)
                    error.cause.shouldBeNull()
                }
            }
        }

    @Test
    fun `a key with an unpaired surrogate is invalid, but not one whose surrogates are all paired`() =
        runTest(timeout = 10.seconds) {
            // Given: keys with a lone high surrogate, a lone low one, a high one left at the end by cutting an emoji,
            // and a pair in the wrong order, which the SDK would each send with "?" for the lone unit
            // (KeyEncodingTest); and keys whose surrogates are all paired
            val refused = listOf("photo\uD800.jpg", "photo\uDC00.jpg", "Trip \uD83D", "\uDE00\uD83D.jpg")
            val accepted = listOf("Trip $GRINNING_FACE", GRINNING_FACE, "a/$GRINNING_FACE$GRINNING_FACE/b.jpg")
            val resolver = resolver(null)

            // When / Then: each refused key is invalid, with nothing underneath
            refused.forEachIndexed { index, key ->
                withClue("refused key $index") {
                    val error = failure(resolver, S3Path.fromString(key))
                    error shouldMatch unpairedSurrogate
                    error.cause.shouldBeNull()
                }
            }

            // and each other key comes back as it is
            accepted.forEach { key -> withClue(key) { resolver.key(S3Path.fromString(key)) shouldBe key } }
        }

    @Test
    fun `a key with a dot segment is invalid, but not one with percent-encoded dots or a dot within a segment`() =
        runTest(timeout = 10.seconds) {
            // Given: keys with a "." or ".." segment first, in the middle, last and alone; and keys whose dots are
            // within a segment, or percent-encoded, which the SDK escapes again (KeyEncodingTest)
            val refused = listOf(
                "a/../b.jpg" to "..",
                "./a.jpg" to ".",
                "a/." to ".",
                "a/./b.jpg" to ".",
                "../a.jpg" to "..",
                "a/.." to "..",
                "." to ".",
                ".." to "..",
                "a/b/./../c.jpg" to "."
            )
            val accepted = listOf(
                "%2E%2E/a.jpg",
                "a/%2E%2E/b.jpg",
                "a/%2e/b.jpg",
                "a/.%2E/b.jpg",
                "a..b/c.jpg",
                ".../a.jpg",
                ".hidden/a.jpg",
                "a/.b",
                "a./b",
                "a/ ../b",
                "a/.. /b",
                ".\u0301/a.jpg"
            )
            val resolver = resolver(null)

            // When / Then: each refused key is invalid, naming its first dot segment, with nothing underneath
            refused.forEach { (key, segment) ->
                withClue(key) {
                    val error = failure(resolver, S3Path.fromString(key))
                    error shouldMatch dotSegment(segment)
                    error.cause.shouldBeNull()
                }
            }

            // and each other key comes back as it is
            accepted.forEach { key -> withClue(key) { resolver.key(S3Path.fromString(key)) shouldBe key } }
        }

    @Test
    fun `a key that fails more than one check gets the first one's error`() = runTest(timeout = 10.seconds) {
        // Given: keys with a leading "/" and a ".." segment, an unpaired surrogate or 1,025 bytes; keys with an
        // unpaired surrogate and 1,025 bytes (1,024 "a" and the "?" it would be sent as) or a ".." segment; and a key
        // of 1,025 bytes with a ".." segment
        val cases = listOf(
            "/../a.jpg" to leadingSlash,
            "/\uD800.jpg" to leadingSlash,
            "/" + "a".repeat(1_024) to leadingSlash,
            "\uD800" + "a".repeat(1_024) to unpairedSurrogate,
            "../\uD800" to unpairedSurrogate,
            "../" + "a".repeat(1_022) to tooLong(1_025)
        )

        cases.forEachIndexed { index, (key, expected) ->
            // When
            val error = failure(resolver(null), S3Path.fromString(key))

            // Then: in the order empty, leading "/", unpaired surrogate, length, dot segments
            withClue("case $index") { error shouldMatch expected }
        }
    }

    @Test
    fun `a prefix is resolved and checked as a key is, with a suggestion of its own for an empty one`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that answers "us-east-1:identity-1"; string prefixes with and without a trailing "/",
            // only a space, and an empty segment; and prefixes each key rule refuses, two of them built by functions
            val provider = ScriptedIdentityIdProvider()
            val resolver = resolver(provider)
            val accepted = listOf("photos/", "photos", " ", "dir//")
            val emptyPrefix = AmplifyS3ValidationException(
                "The path is empty.",
                "Pass a key prefix, such as \"public/\". To list the whole bucket, use s3Client."
            )
            val refused = listOf(
                S3Path.fromString("") to emptyPrefix,
                S3Path.fromIdentityId { "" } to emptyPrefix,
                S3Path.fromString("/photos/") to leadingSlash,
                S3Path.fromIdentityId { "/private/$it/" } to leadingSlash,
                S3Path.fromString("photos\uD800/") to unpairedSurrogate,
                S3Path.fromString("a".repeat(1_025)) to tooLong(1_025)
            )

            // When / Then: each accepted prefix comes back as it is, and an identity prefix with the identity ID
            accepted.forEach { prefix ->
                withClue(prefix) { resolver.prefix(S3Path.fromString(prefix)) shouldBe prefix }
            }
            resolver.prefix(S3Path.fromIdentityId { "private/$it/" }) shouldBe "private/us-east-1:identity-1/"

            // and each refused one gets the key rule's error, the empty one with a prefix's suggestion, with nothing
            // underneath; the resolver asked the provider once for all its identity paths
            refused.forEachIndexed { index, (path, expected) ->
                withClue("case $index") {
                    val error = shouldThrow<AmplifyS3Exception> { resolver.prefix(path) }
                    error shouldMatch expected
                    error.cause.shouldBeNull()
                }
            }
            provider.calls shouldBe 1
        }

    @Test
    fun `a prefix may have the dot segments a key may not, since it is sent in the query`() =
        runTest(timeout = 10.seconds) {
            // Given: prefixes with a "." or ".." segment last, first, in the middle and alone, each paired with the
            // segment the key rule names
            val prefixes = listOf(
                "photos/." to ".",
                "photos/.." to "..",
                "./" to ".",
                "../photos/" to "..",
                "a/./b/" to ".",
                "a/../b/" to "..",
                "." to ".",
                ".." to ".."
            )
            val resolver = resolver(null)

            prefixes.forEach { (prefix, segment) ->
                withClue(prefix) {
                    // When / Then: each is a valid prefix, as it is
                    resolver.prefix(S3Path.fromString(prefix)) shouldBe prefix

                    // and an invalid key
                    failure(resolver, S3Path.fromString(prefix)) shouldMatch dotSegment(segment)
                }
            }
        }

    @Test
    fun `one resolver asks the provider once for all its paths, and a new resolver asks again`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that answers a new identity ID on each call, and the context it belongs to
            val provider = ScriptedIdentityIdProvider()
            val context = ServiceContext(mockk(), provider, mockk())

            // When: one resolver resolves two identity paths and a string path, as copy would, and then a new
            // resolver resolves an identity path
            val resolver = context.pathResolver()
            val source = resolver.key(identityPath)
            val destination = resolver.key(S3Path.fromIdentityId { "protected/$it/b.txt" })
            val other = resolver.key(S3Path.fromString("public/c.txt"))
            val next = context.pathResolver().key(identityPath)

            // Then: the first two share the first identity ID, from one call, and the string path made none; the new
            // resolver's key has the second identity ID, from a second call
            source shouldBe "private/us-east-1:identity-1/a.txt"
            destination shouldBe "protected/us-east-1:identity-1/b.txt"
            other shouldBe "public/c.txt"
            next shouldBe "private/us-east-1:identity-2/a.txt"
            provider.calls shouldBe 2
        }

    @Test
    fun `a failed call or an empty or null answer isn't kept, so the resolver's next path asks again`() =
        runTest(timeout = 10.seconds) {
            // Given: providers whose first call fails, by throwing, by answering "" or by returning null as Java code
            // can, and whose later calls answer
            val cases = listOf(
                ScriptedIdentityIdProvider(IllegalStateException("Not signed in yet.")) to providerFailed,
                ScriptedIdentityIdProvider(answer = { if (it == 1) "" else "us-east-1:identity-$it" }) to
                    emptyIdentityId,
                ScriptedIdentityIdProvider(answer = { if (it == 1) javaNull() else "us-east-1:identity-$it" }) to
                    nullIdentityId
            )

            cases.forEach { (provider, firstFailure) ->
                // When: one resolver resolves an identity path three times
                val resolver = resolver(provider)
                val first = failure(resolver, identityPath)
                val second = resolver.key(identityPath)
                val third = resolver.key(identityPath)

                // Then: the first fails; the second has the identity ID of a second call, which the third reuses
                first shouldMatch firstFailure
                second shouldBe "private/us-east-1:identity-2/a.txt"
                third shouldBe second
                provider.calls shouldBe 2
            }
        }

    @Test
    fun `an identity path needs an identity ID provider, and a string path doesn't`() = runTest(timeout = 10.seconds) {
        // Given: a client with no identity ID provider
        val resolver = resolver(null)

        // When: one resolver resolves an identity path, then a string path
        val error = failure(resolver, identityPath)
        val key = resolver.key(S3Path.fromString("public/a.txt"))

        // Then: a configuration error with nothing underneath, and the string path's key
        error shouldMatch noProvider
        error.cause.shouldBeNull()
        key shouldBe "public/a.txt"
    }

    @Test
    fun `any failure of the provider is a credentials error with what it threw as the cause`() =
        runTest(timeout = 10.seconds) {
            // Given: providers that throw an error of their own, an IOException, their own CancellationException
            // while the caller is active, and an AmplifyS3Exception, as a test double can
            val thrown = listOf(
                IllegalStateException("No user is signed in."),
                IOException("The network is down."),
                CancellationException("The provider gave up."),
                AmplifyS3NotFoundException("The identity does not exist.", "Sign in again.")
            )

            thrown.forEach { thrownByProvider ->
                // When
                val error = failure(resolver(ScriptedIdentityIdProvider(thrownByProvider)), identityPath)

                // Then: the same texts for each, whatever its type, and its own error as the cause
                withClue(thrownByProvider) {
                    error shouldMatch providerFailed
                    error.cause shouldBeSameInstanceAs thrownByProvider
                }
            }
        }

    @Test
    fun `a provider whose own timeout fires is a credentials error, though it threw a CancellationException`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider whose withTimeout fires while its caller is active
            val provider = IdentityIdProvider { withTimeout(1.seconds) { awaitCancellation() } }

            // When
            val error = failure(resolver(provider), identityPath)

            // Then: decided by the caller, which is still active, not by the exception's type
            error shouldMatch providerFailed
            error.cause.shouldBeInstanceOf<TimeoutCancellationException>()
        }

    @Test
    fun `an empty identity ID is a credentials error, whatever key the path would build from it`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that answers "", and paths that would build "private//a.txt" and "/a.txt"
            val provider = ScriptedIdentityIdProvider(answer = { "" })
            val paths = listOf(identityPath, S3Path.fromIdentityId { "$it/a.txt" })

            paths.forEach { path ->
                // When
                val error = failure(resolver(provider), path)

                // Then: the provider's failure, with nothing underneath, rather than a key or a leading "/" error
                error shouldMatch emptyIdentityId
                error.cause.shouldBeNull()
            }
        }

    @Test
    fun `a provider that returns null, as Java code can, is a credentials error with nothing underneath`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that returns null, though its type says it can't
            val provider = IdentityIdProvider { javaNull() }

            // When
            val error = failure(resolver(provider), identityPath)

            // Then: the provider's failure, not the unexpected failure a NullPointerException would become
            error shouldMatch nullIdentityId
            error.cause.shouldBeNull()
        }

    @Test
    fun `a path whose function returns null, as Java code can, is a validation error with nothing underneath`() =
        runTest(timeout = 10.seconds) {
            // Given: a function that returns null, though its type says it can't
            val path = S3Path.fromIdentityId { javaNull() }

            // When
            val error = failure(resolver(ScriptedIdentityIdProvider()), path)

            // Then: the function's failure, not the unexpected failure a NullPointerException would become
            error shouldMatch functionReturnedNull
            error.cause.shouldBeNull()
        }

    @Test
    fun `a path whose function throws is a validation error, with a redacted cause`() = runTest(timeout = 10.seconds) {
        // Given: a function that throws, naming the identity ID it was given
        val path = S3Path.fromIdentityId { throw IllegalStateException("No folder for $it.") }

        // When
        val error = failure(resolver(ScriptedIdentityIdProvider()), path)

        // Then: the cause names the class and keeps the stack trace, but not the message, which has the identity ID
        error shouldMatch functionFailed
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
        error.stackTraceToString() shouldNotContain "us-east-1:identity-1"
    }

    @Test
    fun `a cancelled caller doesn't ask the provider`() = runTest(timeout = 10.seconds) {
        // Given: a provider that counts its calls
        val provider = ScriptedIdentityIdProvider()

        // When: an identity path is resolved in a coroutine cancelled before it starts
        val outcome = inCancelledCaller { resolver(provider).key(identityPath) }

        // Then
        outcome.shouldBeInstanceOf<CancellationException>()
        provider.calls shouldBe 0
    }

    @Test
    fun `a cancelled caller still resolves a string path, and an identity path from the identity ID kept`() =
        runTest(timeout = 10.seconds) {
            // Given: a resolver that has resolved an identity path, and a provider that counts its calls
            val provider = ScriptedIdentityIdProvider()
            val resolver = resolver(provider)
            resolver.key(identityPath)

            // When: in cancelled coroutines, it resolves a string path and another identity path
            val string = inCancelledCaller { resolver.key(S3Path.fromString("public/a.txt")) }
            val identity = inCancelledCaller { resolver.key(S3Path.fromIdentityId { "protected/$it/b.txt" }) }

            // Then: only the provider's call checks for a cancel, so both give their keys, with no second call
            string shouldBe "public/a.txt"
            identity shouldBe "protected/us-east-1:identity-1/b.txt"
            provider.calls shouldBe 1
        }

    @Test
    fun `with no provider, a cancelled caller's identity path is still a configuration error`() =
        runTest(timeout = 10.seconds) {
            // When: an identity path is resolved without a provider, in a coroutine cancelled before it starts
            val outcome = inCancelledCaller { resolver(null).key(identityPath) }

            // Then
            outcome.shouldBeInstanceOf<AmplifyS3ConfigurationException>() shouldMatch noProvider
        }

    @Test
    fun `a provider failing once its caller is cancelled ends in the cancellation, however it fails`() =
        runTest(timeout = 10.seconds) {
            // Given: providers that wait at a gate that ignores cancellation, then throw, answer "" or return null
            val failures = listOf<() -> String>(
                { throw IllegalStateException("No user is signed in.") },
                { "" },
                { javaNull() }
            )

            failures.forEach { fail ->
                // When: the caller is cancelled while its provider waits
                val gate = CancellationGate()
                val resolver = resolver(
                    IdentityIdProvider {
                        gate.pass()
                        fail()
                    }
                )
                val thrown = gate.endWhenCancelled(this) { resolver.key(identityPath) }

                // Then: the cancellation, not a credentials error
                thrown.shouldBeInstanceOf<CancellationException>()
            }
        }

    @Test
    fun `a provider's own CancellationException once its caller is cancelled is rethrown as it is`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that waits at a gate that ignores cancellation, then throws a CancellationException of
            // its own
            val own = CancellationException("The provider gave up.")
            val gate = CancellationGate()
            val resolver = resolver(
                IdentityIdProvider {
                    gate.pass()
                    throw own
                }
            )

            // When: the caller is cancelled while the provider waits
            val thrown = gate.endWhenCancelled(this) { resolver.key(identityPath) }

            // Then: the provider's exception itself, as perform rethrows it, rather than the caller's
            thrown?.asThrown() shouldBeSameInstanceAs own
        }

    @Test
    fun `a provider that answers once its caller is cancelled still gives the key`() = runTest(timeout = 10.seconds) {
        // Given: a provider that waits at a gate that ignores cancellation, then answers
        val gate = CancellationGate()
        val resolver = resolver(
            IdentityIdProvider {
                gate.pass()
                "us-east-1:identity-1"
            }
        )
        var key: String? = null

        // When: the caller is cancelled while the provider waits
        val thrown = gate.endWhenCancelled(this) { key = resolver.key(identityPath) }

        // Then: the key, as a call that succeeds after a cancel gives its value in perform
        thrown.shouldBeNull()
        key shouldBe "private/us-east-1:identity-1/a.txt"
    }

    @Test
    fun `a provider that ends with its caller's cancellation ends in that cancellation`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that waits until it is cancelled, as one does that honours cancellation
            val reached = CompletableDeferred<Unit>()
            val resolver = resolver(
                IdentityIdProvider {
                    reached.complete(Unit)
                    awaitCancellation()
                }
            )

            // When: the caller is cancelled while the provider waits
            var thrown: Throwable? = null
            val caller = launch {
                try {
                    resolver.key(identityPath)
                } catch (e: Throwable) {
                    thrown = e
                }
            }
            reached.await()
            caller.cancelAndJoin()

            // Then: the cancellation, not a credentials error
            thrown.shouldBeInstanceOf<CancellationException>()
        }
}

/**
 * An identity ID provider whose calls throw [failures] in order and then answer [answer] for their call number,
 * "us-east-1:identity-<number>" unless a test passes its own; it counts its calls.
 */
private class ScriptedIdentityIdProvider(
    vararg failures: Exception,
    private val answer: (call: Int) -> String = { "us-east-1:identity-$it" }
) : IdentityIdProvider {
    private val failures = failures.toList()
    private val count = AtomicInteger()

    /** How many times it was asked. */
    val calls: Int
        get() = count.get()

    override suspend fun getIdentityId(): String {
        val call = count.incrementAndGet()
        failures.getOrNull(call - 1)?.let { throw it }
        return answer(call)
    }
}

// Characters 2, 3 and 4 bytes long in UTF-8; the last is two UTF-16 units.
private const val E_ACUTE = "\u00E9"
private const val EURO = "\u20AC"
private const val GRINNING_FACE = "\uD83D\uDE00"
