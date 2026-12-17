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

import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3ClientConfiguration
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Bucket
import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.mockk
import kotlin.reflect.KFunction
import org.junit.Test

private const val NAME = "Set its S3BucketInfo.bucketName to the bucket's name."
private const val REGION = "Set its S3BucketInfo.region to the bucket's region, such as \"us-east-1\"."
private const val MISSING = "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
private const val INFO = "The bucket in S3Bucket.fromBucketInfo"
private const val PHOTOS = "The bucket \"my-photos\" in S3Bucket.fromBucketInfo"
private const val CHARSET = "a character other than a lowercase letter, a digit or a hyphen"

// One name spelled two ways: with a precomposed é (NFC), and with an e and a combining acute accent (NFD).
private val COMPOSED = "caf${Char(0x00E9)}"
private val DECOMPOSED = "cafe${Char(0x0301)}"

/** How an operation's S3Bucket resolves to a scope and an SDK client: Swift's resolution tests, plus D33's check. */
@OptIn(ExperimentalAmplifyApi::class)
class BucketResolverTest {
    // The default bucket in us-east-1; buckets in its region and in eu-west-1, and "app", which lists the default
    // bucket again, as a file from ampx 1.1 does.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf(
            "app" to S3BucketInfo("my-app-bucket", "us-east-1"),
            "photos" to S3BucketInfo("my-photos", "us-east-1"),
            "archive" to S3BucketInfo("my-archive", "eu-west-1")
        )
    )

    private val root = mockk<S3Client>(relaxed = true)

    // The settings the constructor checks for [configuration]; the registry gets their configured scopes.
    private fun settings(configuration: AmplifyS3ClientConfiguration = this.configuration) =
        ClientSettings.validate(configuration, AmplifyS3ClientOptions.defaults())

    // The resolver of a client with [settings], whose default region's plain SDK client is [root].
    private fun resolver(
        settings: ClientSettings = settings(),
        copy: (S3Client, String, Boolean) -> S3Client = { _, _, _ -> mockk(relaxed = true) }
    ) = ServiceContext(settings, null, SdkClientCache(root, settings.configuration.region, copy = copy)).buckets

    private fun info(bucketName: String, region: String = "eu-west-1") =
        S3Bucket.fromBucketInfo(S3BucketInfo(bucketName, region))

    private fun invalid(message: String, recoverySuggestion: String) =
        AmplifyS3ValidationException(message, recoverySuggestion)

    private fun missingName(name: String) =
        invalid("No bucket named \"$name\" is in AmplifyS3ClientConfiguration.buckets.", MISSING)

    private fun accelerationRefused(bucketName: String) = AmplifyS3ConfigurationException(
        "S3 Transfer Acceleration can't be used with the bucket \"$bucketName\", whose name has a dot or an " +
            "upper-case letter.",
        "Set useAccelerateEndpoint to false in this operation's options, or in AmplifyS3ClientOptions: S3 Transfer " +
            "Acceleration needs a bucket name without dots or upper-case letters."
    )

    // Resolving [bucket] throws [expected]'s subtype with its texts, which toString() shows, and no cause.
    private fun BucketResolver.shouldRefuse(
        bucket: S3Bucket?,
        expected: AmplifyS3Exception,
        accelerate: Boolean = false,
        passedAs: String? = null
    ) {
        val error = shouldThrow<AmplifyS3Exception> { scope(bucket, accelerate, passedAs) }
        withClue(bucket) {
            error.toString() shouldBe expected.toString()
            error.cause.shouldBeNull()
        }
    }

    @Test
    fun `null is the default bucket, in the default region`() {
        // Given: clients whose default buckets are in us-east-1 and in eu-central-1
        val other = resolver(settings(AmplifyS3ClientConfiguration("eu-central-1", "my-app-bucket")))

        // When / Then
        resolver().scope(null, accelerate = false) shouldBe ScopeKey.of("my-app-bucket", "us-east-1")
        other.scope(null, accelerate = false) shouldBe ScopeKey.of("my-app-bucket", "eu-central-1")
    }

    @Test
    fun `a fromOutputs name resolves to its entry, in the entry's region`() {
        // Given
        val resolver = resolver()

        // When / Then: "app" names the default bucket again, so it has null's scope
        resolver.scope(S3Bucket.fromOutputs("photos"), accelerate = false) shouldBe
            ScopeKey.of("my-photos", "us-east-1")
        resolver.scope(S3Bucket.fromOutputs("archive"), accelerate = false) shouldBe
            ScopeKey.of("my-archive", "eu-west-1")
        resolver.scope(S3Bucket.fromOutputs("app"), accelerate = false) shouldBe
            resolver.scope(null, accelerate = false)
    }

    @Test
    fun `a fromOutputs name that buckets doesn't have is validation, naming it`() {
        // Given: names that aren't keys of buckets: another name, "photos" with other case or a trailing space, an
        // empty name and an entry's bucket name; and a client with no buckets
        val resolver = resolver()
        val noBuckets = resolver(settings(AmplifyS3ClientConfiguration("us-east-1", "my-app-bucket")))

        // When / Then
        listOf("videos", "Photos", "photos ", "", "my-photos").forEach {
            resolver.shouldRefuse(S3Bucket.fromOutputs(it), missingName(it))
        }
        noBuckets.shouldRefuse(S3Bucket.fromOutputs("photos"), missingName("photos"))
    }

    @Test
    fun `a fromOutputs name with a control character is validation, without the name`() {
        // Given: names with NUL, LF and an ANSI escape sequence, none of which the constructor lets a buckets name hold
        val resolver = resolver()
        val expected = invalid(
            "No bucket in AmplifyS3ClientConfiguration.buckets has the name passed to S3Bucket.fromOutputs, which " +
                "contains a control character.",
            MISSING
        )

        // When / Then
        listOf("pho${Char(0)}tos", "photos\n", "photos${Char(0x1B)}[2J").forEach {
            resolver.shouldRefuse(S3Bucket.fromOutputs(it), expected)
        }
    }

    @Test
    fun `a fromBucketInfo bucket is used as given, in its own region`() {
        // Given: buckets that aren't configured: one in the default region, an entry's name in eu-west-1, the default
        // bucket's name in another region, a legacy us-east-1 name, names of 3 and 255 characters, an access point
        // alias, and an access point ARN, which, like the constructor, the resolver doesn't refuse yet (Q14)
        val resolver = resolver()
        val infos = listOf(
            S3BucketInfo("my-other-bucket", "us-east-1"),
            S3BucketInfo("my-photos", "eu-west-1"),
            S3BucketInfo("my-app-bucket", "ap-south-1"),
            S3BucketInfo("My.Legacy_Bucket", "us-east-1"),
            S3BucketInfo("abc", "eu-west-1"),
            S3BucketInfo("a".repeat(255), "us-east-1"),
            S3BucketInfo("my-access-point-hrzrlukc5m36ft7okagglf3gmwluquse1b-s3alias", "us-west-2"),
            S3BucketInfo("arn:aws:s3:us-west-2:111122223333:accesspoint/my-access-point", "us-west-2")
        )

        // When / Then: each scope holds its own name and region, exactly; the default bucket's is null's scope
        infos.forEach { info ->
            val scope = resolver.scope(S3Bucket.fromBucketInfo(info), accelerate = false)
            withClue(info) {
                scope.bucket shouldBe info.bucketName
                scope.region shouldBe info.region
            }
        }
        resolver.scope(info("my-app-bucket", "us-east-1"), accelerate = false) shouldBe
            resolver.scope(null, accelerate = false)

        // And: NFD makes KELVIN SIGN "K", so this name is sent as "Keys", a legacy us-east-1 name (Q14)
        resolver.scope(info("${Char(0x212A)}eys", "us-east-1"), accelerate = false).bucket shouldBe "Keys"
    }

    @Test
    fun `an invalid fromBucketInfo is validation, in the constructor's order`() {
        // Given: names that are blank, hold whitespace (the shared vectors among them) or a control character; regions
        // that are blank, hold whitespace or a control character, or a character outside [a-z0-9-]; and pairs that
        // fail both, among them a name with a control character with each kind of invalid region
        val controlName = invalid("$INFO has a bucket name that contains a control character.", NAME)
        val cases = listOf(
            info("") to invalid("$INFO has an empty or blank bucket name.", NAME),
            info(" \n") to invalid("$INFO has an empty or blank bucket name.", NAME),
            info(" ${Char(0x3000)}") to invalid("$INFO has an empty or blank bucket name.", NAME),
            info("my photos") to invalid("$INFO has the bucket name \"my photos\", which contains whitespace.", NAME),
            info("my-photos\n") to
                invalid("$INFO has the bucket name \"my-photos\n\", which contains whitespace.", NAME),
            info("my${Char(0x200B)}photos") to
                invalid("$INFO has the bucket name \"my${Char(0x200B)}photos\", which contains whitespace.", NAME),
            info("my${Char(0x1C)}photos") to controlName,
            info("my-photos${Char(0)}") to controlName,
            info("my-photos", "") to invalid("$PHOTOS has an empty or blank region.", REGION),
            info("my-photos", "\t") to invalid("$PHOTOS has an empty or blank region.", REGION),
            info("my-photos", " eu-west-1") to
                invalid("$PHOTOS has the region \" eu-west-1\", which contains whitespace.", REGION),
            info("my-photos", "us-east-1${Char(0x85)}") to
                invalid("$PHOTOS has the region \"us-east-1${Char(0x85)}\", which contains whitespace.", REGION),
            info("my-photos", "eu-west-1${Char(1)}") to
                invalid("$PHOTOS has a region that contains a control character.", REGION),
            info("my-photos", "eu-west-1.example.com") to
                invalid("$PHOTOS has the region \"eu-west-1.example.com\", which contains $CHARSET.", REGION),
            info("my-photos", "EU-WEST-1") to
                invalid("$PHOTOS has the region \"EU-WEST-1\", which contains $CHARSET.", REGION),
            info("my-photos", "eu-w${Char(0xE9)}st-1") to
                invalid("$PHOTOS has the region \"eu-w${Char(0xE9)}st-1\", which contains $CHARSET.", REGION),
            info("", "") to invalid("$INFO has an empty or blank bucket name.", NAME),
            info("my photos", "") to
                invalid("$INFO has the bucket name \"my photos\", which contains whitespace.", NAME),
            info("my${Char(0)}photos", "") to controlName,
            info("my${Char(0x1B)}photos", " eu-west-1") to controlName,
            info("my${Char(0x7F)}photos", "eu-west-1${Char(1)}") to controlName,
            info("my${Char(0)}photos", "EU-WEST-1") to controlName
        )

        // When / Then: each is refused with its text and suggestion, and no cause; a region's text names the bucket,
        // whose name is valid by then, and when both are invalid the name's problem is reported, as for an entry, so
        // no region's text shows a name's control character
        val resolver = resolver()
        cases.forEach { (bucket, expected) -> resolver.shouldRefuse(bucket, expected) }
    }

    @Test
    fun `the option a copy passes goes into a fromBucketInfo bucket's texts and a fromOutputs text without the name`() {
        // Given: the option copy passes for its source's bucket, and buckets that fail each kind of check, among them
        // a fromOutputs name with a control character, which no text quotes
        val resolver = resolver()
        val option = "S3CopyOptions.sourceBucket"
        val passed = "$INFO, passed as $option,"
        val photos = "$PHOTOS, passed as $option,"
        val cases = listOf(
            info("") to invalid("$passed has an empty or blank bucket name.", NAME),
            info("my photos") to invalid("$passed has the bucket name \"my photos\", which contains whitespace.", NAME),
            info("my${Char(0)}photos") to invalid("$passed has a bucket name that contains a control character.", NAME),
            info("my-photos", "") to invalid("$photos has an empty or blank region.", REGION),
            info("my-photos", "EU-WEST-1") to
                invalid("$photos has the region \"EU-WEST-1\", which contains $CHARSET.", REGION),
            S3Bucket.fromOutputs("vid${Char(7)}eos") to invalid(
                "No bucket in AmplifyS3ClientConfiguration.buckets has the name passed to S3Bucket.fromOutputs in " +
                    "$option, which contains a control character.",
                MISSING
            ),
            S3Bucket.fromOutputs("videos") to missingName("videos")
        )

        // When / Then: each fromBucketInfo text names the option after its subject, and the fromOutputs text that
        // leaves out the name names it too, so a copy's two buckets can be told apart even by a name that can't be
        // quoted; the fromOutputs text that quotes the name is the one every operation gets; and valid buckets
        // resolve as they do without the option
        cases.forEach { (bucket, expected) -> resolver.shouldRefuse(bucket, expected, passedAs = option) }
        listOf(info("my-photos"), S3Bucket.fromOutputs("photos")).forEach {
            resolver.scope(it, accelerate = false, passedAs = option) shouldBe resolver.scope(it, accelerate = false)
        }
    }

    @Test
    fun `a fromBucketInfo bucket gets the constructor's checks of a buckets entry, with the same texts`() {
        // Given: values that each fail one of the constructor's checks of a buckets entry
        val infos = listOf(
            S3BucketInfo(" ", "eu-west-1"),
            S3BucketInfo("my photos", "eu-west-1"),
            S3BucketInfo("my${Char(0x7F)}photos", "eu-west-1"),
            S3BucketInfo("my-photos", ""),
            S3BucketInfo("my-photos", "eu west 1"),
            S3BucketInfo("my-photos", "eu-west-1${Char(0x9F)}"),
            S3BucketInfo("my-photos", "eu_west_1")
        )

        infos.forEach { info ->
            // When: the constructor checks them as the "photos" entry, and the resolver as a fromBucketInfo bucket
            val entry = shouldThrow<AmplifyS3ValidationException> {
                settings(configuration.copy(buckets = mapOf("photos" to info)))
            }
            val resolved = shouldThrow<AmplifyS3ValidationException> {
                resolver().scope(S3Bucket.fromBucketInfo(info), accelerate = false)
            }

            // Then: one check, one suggestion, and one text after each subject
            withClue(info) {
                resolved.recoverySuggestion shouldBe entry.recoverySuggestion
                resolved.message!!.substringAfter(" in S3Bucket.fromBucketInfo ") shouldBe
                    entry.message!!.substringAfter("The bucket \"photos\" in buckets ")
            }
        }
    }

    @Test
    fun `a configured bucket resolves to its configured scope however it is named`() {
        // Given: the scopes the constructor registers the client's context for
        val settings = settings()
        val resolver = resolver(settings)

        // When / Then: null, each buckets name, and an entry's bucket and region as a fromBucketInfo bucket resolve to
        // a configured scope, so routing and the registry agree; a bucket that isn't configured, and an entry's
        // bucket name in another region, don't
        listOf(
            null,
            S3Bucket.fromOutputs("app"),
            S3Bucket.fromOutputs("photos"),
            S3Bucket.fromOutputs("archive"),
            info("my-archive", "eu-west-1")
        ).forEach { withClue(it) { (resolver.scope(it, false) in settings.configuredScopes) shouldBe true } }
        listOf(info("my-other-bucket", "us-east-1"), info("my-photos", "eu-west-1")).forEach {
            withClue(it) { (resolver.scope(it, false) in settings.configuredScopes) shouldBe false }
        }
    }

    @Test
    fun `NFC and NFD spellings of a bucket name give one scope, the configured one, while a buckets name is exact`() {
        // Given: a buckets entry whose friendly name and bucket name are spelled with a precomposed é
        val settings = settings(
            configuration.copy(buckets = mapOf(COMPOSED to S3BucketInfo("$COMPOSED-uploads", "eu-west-1")))
        )
        val resolver = resolver(settings)

        // When: the entry, and its bucket in both spellings as fromBucketInfo buckets, are resolved
        val scopes = listOf(
            S3Bucket.fromOutputs(COMPOSED),
            info("$COMPOSED-uploads"),
            info("$DECOMPOSED-uploads")
        ).map { resolver.scope(it, accelerate = false) }

        // Then: one scope, the configured one, in NFD; Kotlin compares a buckets name by code unit, so the friendly
        // name's other spelling is another name
        scopes.toSet() shouldBe setOf(ScopeKey.of("$DECOMPOSED-uploads", "eu-west-1"))
        (scopes[0] in settings.configuredScopes) shouldBe true
        scopes[0].bucket shouldBe "$DECOMPOSED-uploads"
        resolver.shouldRefuse(S3Bucket.fromOutputs(DECOMPOSED), missingName(DECOMPOSED))
    }

    @Test
    fun `acceleration refuses a bucket name with a dot or an upper-case letter, after the bucket's own checks`() {
        // Given: a dotted default bucket and an upper-case entry, which the constructor accepts, and buckets that the
        // rule refuses or doesn't: "A" and "Z" are refused and "@" and "[", their ASCII neighbors, aren't; KELVIN SIGN
        // is "K" in NFD, the form a request sends; a Multi-Region Access Point's alias ends in ".mrap"
        val mrap = "arn:aws:s3::123456789012:accesspoint/mfzwi23gnjvgw.mrap"
        val resolver = resolver(
            settings(
                AmplifyS3ClientConfiguration(
                    region = "us-east-1",
                    bucket = "my.app.bucket",
                    buckets = mapOf(
                        "legacy" to S3BucketInfo("MyLegacyBucket", "us-east-1"),
                        "photos" to S3BucketInfo("my-photos", "eu-west-1")
                    )
                )
            )
        )
        val refused = listOf(
            null to "my.app.bucket",
            S3Bucket.fromOutputs("legacy") to "MyLegacyBucket",
            info("my.photos") to "my.photos",
            info("My.Legacy_Bucket", "us-east-1") to "My.Legacy_Bucket",
            info("Abucket") to "Abucket",
            info("my-Zbucket") to "my-Zbucket",
            info("my${Char(0x212A)}bucket") to "myKbucket",
            info(mrap, "us-east-1") to mrap
        )
        // D33's rule: an underscore passes it, though the SDK's endpoint rules refuse such a name once the accelerated
        // request is sent, which PR 05 maps to a configuration error; upper-case means ASCII, as in those rules.
        val accepted = listOf(
            S3Bucket.fromOutputs("photos"),
            info("my-photos-2"),
            info("my_legacy_bucket", "us-east-1"),
            info("my@bucket"),
            info("my[bucket"),
            info("my-${Char(0x0414)}-bucket")
        )

        // When / Then: with acceleration, configuration, naming the bucket as sent; without it, each resolves
        refused.forEach { (bucket, sent) ->
            resolver.shouldRefuse(bucket, accelerationRefused(sent), accelerate = true)
            resolver.scope(bucket, accelerate = false).bucket shouldBe sent
        }
        accepted.forEach { resolver.scope(it, accelerate = true) shouldBe resolver.scope(it, accelerate = false) }

        // And: a bucket that fails its own checks gets their validation error first, with acceleration too
        resolver.shouldRefuse(
            info("my.photos "),
            invalid("$INFO has the bucket name \"my.photos \", which contains whitespace.", NAME),
            accelerate = true
        )
        resolver.shouldRefuse(
            info("my.photos", "EU-WEST-1"),
            invalid(
                "The bucket \"my.photos\" in S3Bucket.fromBucketInfo has the region \"EU-WEST-1\", which contains " +
                    "$CHARSET.",
                REGION
            ),
            accelerate = true
        )
        resolver.shouldRefuse(S3Bucket.fromOutputs("Legacy"), missingName("Legacy"), accelerate = true)
    }

    @Test
    fun `each region and acceleration setting has one SDK client, which the region's buckets share`() {
        // Given: a resolver whose copies of the root are recorded, and four scopes, two in each region
        val copies = mutableListOf<Pair<String, Boolean>>()
        val resolver = resolver { from, region, accelerate ->
            from shouldBeSameInstanceAs root
            copies += region to accelerate
            mockk(relaxed = true)
        }
        val scopes = listOf(null, S3Bucket.fromOutputs("photos"), S3Bucket.fromOutputs("archive"), info("my-videos"))
            .map { resolver.scope(it, accelerate = false) }

        // When: each scope's client is looked up without acceleration and with it, then the first and third again
        val plain = scopes.map { resolver.client(it, accelerate = false) }
        val accelerated = scopes.map { resolver.client(it, accelerate = true) }
        val again = listOf(0, 2).flatMap {
            listOf(resolver.client(scopes[it], accelerate = false), resolver.client(scopes[it], accelerate = true))
        }

        // Then: the default region's plain client is the root; each other pair was copied from the root once, and
        // every lookup for one pair returns one instance, whichever bucket asks
        plain[0] shouldBeSameInstanceAs root
        plain[1] shouldBeSameInstanceAs root
        plain[3] shouldBeSameInstanceAs plain[2]
        accelerated[1] shouldBeSameInstanceAs accelerated[0]
        accelerated[3] shouldBeSameInstanceAs accelerated[2]
        listOf(root, plain[2], accelerated[0], accelerated[2]).forEachIndexed { i, made ->
            listOf(root, plain[2], accelerated[0], accelerated[2]).drop(i + 1).forEach {
                it shouldNotBeSameInstanceAs made
            }
        }
        again.zip(listOf(plain[0], accelerated[0], plain[2], accelerated[2])).forEach { (found, made) ->
            found shouldBeSameInstanceAs made
        }
        copies shouldContainExactlyInAnyOrder listOf("us-east-1" to true, "eu-west-1" to false, "eu-west-1" to true)
    }

    @Test
    fun `scope and client have no default for accelerate, so each call site says which endpoint it means`() {
        // Given: the resolver's two lookups (MC 07 #1)
        val lookups = listOf<KFunction<*>>(BucketResolver::scope, BucketResolver::client)

        // When / Then: each takes accelerate, and a call that leaves it out doesn't compile
        lookups.forEach { lookup ->
            withClue(lookup.name) { lookup.parameters.single { it.name == "accelerate" }.isOptional shouldBe false }
        }
    }
}
