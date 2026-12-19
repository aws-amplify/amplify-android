# AmplifyS3Client (experimental)

`AmplifyS3Client` is a standalone Amazon S3 client for Android. You construct it with a credentials provider and a
configuration that names a bucket, and keep it, like the other standalone clients in this repository. It needs no
`Amplify.configure()` and no Storage plugin.

It uploads files and in-memory data, with one PUT or as a multipart upload, and downloads objects to a file or into
memory, with progress, pause, resume and cancel. Uploads and file downloads are saved in a transfer store for their
bucket, so they survive the process: WorkManager keeps the process running while they are active, and starts it again
after the system ends it, and the transfers go on once the app has created a client of their bucket. It also presigns
URLs, and reads the properties of, lists, removes and copies objects.

## Contents

- [Status](#status)
- [Feedback](#feedback)
- [Install](#install)
- [Create a client](#create-a-client)
- [The app's rules](#the-apps-rules)
- [Paths and buckets](#paths-and-buckets)
- [Uploads and downloads](#uploads-and-downloads)
- [URLs, properties, lists, removal and copy](#urls-properties-lists-removal-and-copy)
- [Transfers across process death](#transfers-across-process-death)
- [In the background](#in-the-background)
- [Permissions and the lifecycle rule](#permissions-and-the-lifecycle-rule)
- [The credentials provider](#the-credentials-provider)
- [Signing a user out](#signing-a-user-out)
- [Files the client keeps](#files-the-client-keeps)
- [Errors and privacy](#errors-and-privacy)
- [Escape hatch and logging](#escape-hatch-and-logging)
- [Testing on a device](#testing-on-a-device)
- [Known limitations](#known-limitations)
- [Working on the client](#working-on-the-client)

## Status

| | |
|---|---|
| Stage | Experimental, for feedback |
| API | Marked `@ExperimentalAmplifyApi`, which needs an opt-in (see [Install](#install)). Any release may change or remove it. Only what the module's API dump, `api/aws-storage-s3-client.api`, lists is API: Kotlin's `internal` declarations are public in bytecode, so Java can see constructors and classes that aren't in it. Don't use them |
| Platforms | Android 7.0 (API 24) and later. The unit tests run on the JVM and under Robolectric. Background behaviour was measured on emulators at API 24, 30, 31, 34, 35 and 36, and hasn't been checked on API 29 or on a physical device yet (see [Known limitations](#known-limitations)) |
| Configuration | The `storage` section of a Gen 2 `amplify_outputs.json`, or a configuration built in code. A Gen 1 `amplifyconfiguration.json` is refused with `AmplifyS3ConfigurationException` |
| Amplify categories | Independent of `Amplify.Storage`: the Storage plugin doesn't use this client, and the two share no transfers. The client never reads the plugin's transfer database or touches its WorkManager work |
| Java | Java can create and configure a client, start transfers, control them and close the client: the constructors, every builder, factory and constant, the transfer APIs, an operation's `pause`, `resume`, `cancel`, `state` and `transferId`, and `close()`. Awaiting a result, collecting progress, `listTransfers` and the request APIs are `suspend` functions, which need Kotlin, as does reading a `kotlin.time.Duration` property; the builders take seconds |

`AmplifyS3Exception`, `S3TransferState`, `S3Transfer.Kind`, `S3AccessMethod`, `S3StallTimeout`, `S3ByteRange` and
`S3SubpathStrategy` may gain subtypes or values in a minor release: give a `when` over one an `else` branch.

## Feedback

We want to hear what works, what doesn't, and what is confusing.

Open a GitHub issue on [aws-amplify/amplify-android](https://github.com/aws-amplify/amplify-android/issues) and put
`AmplifyS3Client` in the title.

Useful things to include: the API you called, what you expected, what happened, the exception's class, `message`,
`recoverySuggestion`, `statusCode` and `s3ErrorCode`, the Android version and device, and whether the app was in the
background or had been restarted. Don't include credentials, presigned URLs, identity IDs, or object keys and file paths
that name a user.

## Install

Add the client to your app module. The samples here sign requests with Amplify Auth's credentials, so they also add
`aws-auth-cognito`, and `foundation-bridge`, whose `toAwsCredentialsProvider()` adapts them. At a release, the release
process writes that release's version in place of `<version>`; until the client's first release, there is none.

```kotlin
// build.gradle.kts (app module)
dependencies {
    implementation("com.amplifyframework:aws-storage-s3-client:<version>")
    implementation("com.amplifyframework:aws-auth-cognito:<version>")
    implementation("com.amplifyframework:foundation-bridge:<version>")
}
```

Opt in to the experimental API, for the module or per declaration with `@OptIn(ExperimentalAmplifyApi::class)`:

```kotlin
// build.gradle.kts (app module)
kotlin {
    compilerOptions {
        optIn.add("com.amplifyframework.annotations.ExperimentalAmplifyApi")
    }
}
```

Like the other Amplify Android libraries, the client needs core library desugaring, with `desugar_jdk_libs` 1.2.0 or
later, and `compileSdk` 37 or later: AGP's `checkAarMetadata` fails the build otherwise. It is built with Kotlin 2.4, so
the app's Kotlin compiler must be 2.3 or later to read it: AGP 9's built-in Kotlin uses the Kotlin Gradle plugin 2.2.10
unless the build declares a newer one.

```kotlin
// build.gradle.kts (app module)
android {
    compileSdk = 37
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
```

The library's consumer R8 rules keep what it needs, the WorkManager worker it starts by class name included, so a
minified app adds no rules of its own.

## Create a client

```kotlin
class MyApplication : Application() {
    private val appScope = MainScope()

    // Built here, so that a process WorkManager starts in the background has it too.
    lateinit var storage: AmplifyS3Client

    override fun onCreate() {
        super.onCreate()
        Amplify.addPlugin(AWSCognitoAuthPlugin())
        Amplify.configure(AmplifyOutputs(R.raw.amplify_outputs), this)
        // With several processes, do this and the listing below only in the one that runs WorkManager's workers.
        storage = createStorage()
        // Once per bucket the app transfers in; null is the default bucket.
        for (bucket in listOf(null, S3Bucket.fromOutputs("archive"))) {
            appScope.launch { handleSavedTransfers(storage, bucket) }
        }
    }

    /** A client for amplify_outputs' buckets, signed with the Amplify Auth session's credentials. */
    fun createStorage(): AmplifyS3Client {
        val cognito = CognitoCredentialsProvider()
        return AmplifyS3Client(
            context = this,
            credentialsProvider = cognito.toAwsCredentialsProvider(),
            clientConfiguration = AmplifyS3ClientConfiguration.fromAmplifyOutputs(this, R.raw.amplify_outputs),
            options = AmplifyS3ClientOptions {
                identityIdProvider = IdentityIdProvider { cognito.getIdentityId() }
            }
        )
    }
}
```

Name the class in the manifest's `<application android:name=".MyApplication">`. `handleSavedTransfers` is in
[Transfers across process death](#transfers-across-process-death).

`fromAmplifyOutputs` reads the `storage` section's `bucket_name`, `aws_region` and `buckets` on the calling thread, and
throws `AmplifyS3ConfigurationException` naming the problem by its key's path: a missing or unreadable resource, a Gen 1
file, a missing `storage` section or key, or two different buckets with one name. It also takes the file's JSON text.
To configure without a file:

```kotlin
val configuration = AmplifyS3ClientConfiguration(
    region = "us-east-1",
    bucket = "my-app-media",
    buckets = mapOf("archive" to S3BucketInfo(bucketName = "my-app-archive", region = "eu-west-1"))
)
```

The constructor throws `AmplifyS3ValidationException` for an invalid configuration or option, checked in a fixed order:
the region (blank, with whitespace, or outside `[a-z0-9-]`), the bucket, each `buckets` entry, then the options in the
table's order, then what `configureClient` changed. It throws `AmplifyS3ConfigurationException` if the SDK client can't
be built. It does no I/O on the calling thread. Then, in the background, in the process that runs WorkManager's workers,
it asks for WorkManager, which must be initialised by then (a `Configuration.Provider` initialises it on demand), and
reads the store of each of its buckets that has one, as a bucket has once a persisted transfer or a `listTransfers`
call has used it, so the saved transfers that were running go on at once, signed by its credentials provider: build it
after `Amplify.configure`, as the sample does. Before the device's first unlock, or in another process, it asks for
nothing (see [The app's rules](#the-apps-rules)).

### Options

| Option | Default | What it does |
|---|---|---|
| `identityIdProvider` | null | Returns the identity ID that `S3Path.fromIdentityId` paths are built from, asked at most once per operation. Without it such a path fails with `AmplifyS3ConfigurationException`; a provider that throws, or returns an empty ID, fails it with `AmplifyS3CredentialsException` |
| `defaultUrlExpiration` | 15 minutes | How long a `getUrl` URL is valid when its options set no expiry: finite, at least 1 second, signed in whole seconds. S3 refuses every use of a URL signed for more than 7 days: the client signs one anyway and logs a warning, and a default above that also logs one when the client is created |
| `useAccelerateEndpoint` | false | Whether data requests, the transfers' and `getUrl`'s, use S3 Transfer Acceleration; an operation's options can override it. An accelerated operation on a bucket whose name has a dot or an upper-case letter fails with `AmplifyS3ConfigurationException` |
| `multipartUploadThreshold` | 5 MiB | Uploads larger than this many bytes are multipart uploads; from 0 to 5 GiB |
| `multipartUploadPartSize` | 5 MiB | The part size, from 5 MiB to 5 GiB, doubled until an upload needs fewer than 10,000 parts |
| `progressStallTimeout` | `S3StallTimeout.Disabled` | Fails an upload whose requests send no bytes for this long with `AmplifyS3TransferException`; `S3StallTimeout.Interval` takes a positive, finite duration. An upload's options can override it, or turn it off |
| `configureClient` | null | Customizes the S3 SDK client's configuration; see [Escape hatch and logging](#escape-hatch-and-logging) |

```kotlin
val options = AmplifyS3ClientOptions {
    identityIdProvider = IdentityIdProvider { cognito.getIdentityId() }
    // Fail an upload that sends nothing for 2 minutes.
    progressStallTimeout = S3StallTimeout.Interval(2.minutes)
    // Its retries reach the request APIs, not the transfers.
    configureClient { retryStrategy { maxAttempts = 5 } }
}
```

Java builds the same with `AmplifyS3ClientOptions.builder()…build()`, and seconds for durations:
`defaultUrlExpirationSeconds(…)` and `S3StallTimeout.seconds(…)`.

## The app's rules

These are what the client needs from the app for its transfers to survive the process. Each is measured or explained in
the sections below.

- **Create each `AmplifyS3Client` in `Application.onCreate`, synchronously, and keep a reference,** or use an eager DI
  singleton that `Application.onCreate` creates. Do it for every bucket the app transfers to: a client registers for its
  default bucket and each `buckets` entry. When the system starts the process in the background to go on with saved
  transfers, the background run attaches 9-69 ms after `onCreate` ends (measured), and the client's construction reads
  its buckets' stores, so the transfers go on with no other call, at once, off the main thread, with that client's
  credentials. Its credentials provider must answer from then on: call `Amplify.configure` before building the client
  (with Hilt, inject a `Lazy` of it and `get()` it after). A client built later, on first use, in an `Activity`, or by
  a DI singleton created lazily, isn't there: the run waits 10 s for a client of the bucket and gives up, and
  WorkManager runs it again 38-50 s after a kill, then less often each time (30 s, doubling, up to 5 hours), until a
  client of the bucket is built, or until every transfer that waits was last saved more than 7 days ago. A client the
  garbage collector collects counts as closed. For a bucket the app reaches only through
  `S3Bucket.fromBucketInfo`, add it to the configuration's `buckets`, or launch `listTransfers` for it from
  `Application.onCreate`, as the clients are built, and handle what it returns: the call binds the client to the
  bucket's saved transfers. `Application.onCreate` runs in every process of the app: in an app with several, do this
  only in the process that runs WorkManager's workers (the rule on processes, below).
- **Call `listTransfers` at launch for each bucket** and handle what it returns: the operations of transfers that
  earlier processes started, and each result that WorkManager finished while no operation existed, which it hands out
  once (see [Transfers across process death](#transfers-across-process-death)).
- **WorkManager must be initialised by the end of `Application.onCreate`, before the first client is built.** Keep
  WorkManager's default initializer, make the `Application` a `Configuration.Provider` (Hilt's set-up), or call
  `WorkManager.initialize` in `onCreate`. A client's construction asks for WorkManager at once, off the main thread,
  and a `Configuration.Provider` then initialises it on demand: its configuration must be ready by then, and don't
  also call `WorkManager.initialize`. If WorkManager is initialised later in `onCreate` than a client is built, the
  transfers that client resumes get their background work about 30 s later, when the client asks again; on Android 14
  and later, a process the system starts in the background, as for a push message, is frozen about 10 s after its last
  component ends, and they then wait until the process next runs. An app that disables the initializer and initialises
  after `onCreate`, or never, either crashes in the background each time the system starts it for pending transfers
  (with an `Application` class of its own) or never runs its background transfers (with the default class). Until
  WorkManager is initialised, new persisted transfers and `listTransfers` fail with `AmplifyS3ConfigurationException`,
  though the saved transfers a construction resumes run while the app is visible, and `downloadData` runs without
  background support.
- **An app `WorkerFactory` returns `null` for the workers it doesn't own,** so WorkManager creates the client's own;
  Hilt's `HiltWorkerFactory` does. A factory that throws makes the client's background work fail at once, so persisted
  transfers then run only while the app is visible.
- **Stop transfers with their operations, not with WorkManager.** `cancelAllWork()`, `cancelAllWorkByTag("amplify-s3")`
  and `cancelUniqueWork` stop the client's background work: transfers then wait, `WAITING`, until the next transfer
  starts or resumes, a new client of the bucket is built or lists its transfers, or the app returns to the foreground.
  `pruneWork()` alone stops nothing.
- **Use the client in the process that runs WorkManager's workers,** by default the main process, named after the
  package (`Application.getProcessName()` names the current one from API 28). In an app with several processes, only
  the process that holds a bucket's store keeps its transfers across process death: one in another process than
  WorkManager's runs them only while visible, and a process that finds the store held by another keeps its transfers in
  memory only. A client built in another process asks for nothing at its construction, but its first persisted
  transfer or `listTransfers` there opens the bucket's store and holds it for that process's life: WorkManager's
  process then keeps the bucket's transfers in memory only, with no background runs, until it starts again after the
  other process has ended. WorkManager started in another process, by `WorkManager.initialize` in
  `Application.onCreate`, which runs in every process, or by a `Configuration.Provider` (Hilt's set-up) at that first
  call or at a `downloadData` while the app isn't visible, stops and reschedules the work the main process runs, the
  client's background transfers and the app's own workers included, unless `Configuration.Builder`'s
  `setDefaultProcessName` names the main process: so set it.
- **Direct boot.** A client built before the device's first unlock, as a direct-boot-aware app may build one, asks for
  nothing in the background, WorkManager included, since WorkManager can't run until then, and its saved transfers go
  on at the first need after the unlock, signed by its credentials provider, which must answer by then. Amplify Auth
  can't be configured before the unlock: it reads credential-encrypted storage as it configures, and the uncaught
  error crashes the process. So with Amplify Auth's credentials, call `Amplify.configure`, and build the clients, only
  once the user is unlocked. In `Application.onCreate`, first register a receiver at run time for
  `Intent.ACTION_USER_UNLOCKED`, which manifest receivers don't get (on Android 14 and later a cached app gets it late),
  then check `UserManagerCompat.isUserUnlocked`: if it is true, configure and build at once, else once the unlock comes,
  from that receiver or an `ACTION_BOOT_COMPLETED` one. If the check comes first, an unlock between it and the
  registration reaches neither, and the process stays unconfigured; one between the registration and the check reaches
  both, so do it only once. Then call `listTransfers` for each of their buckets: the call reads the store and binds the
  saved transfers. Before the unlock, start no persisted transfer, call no `listTransfers`, and start no `downloadData`
  while the app isn't visible: each asks for WorkManager. Nor initialise WorkManager then: keep its default initializer,
  which runs at the unlock, or call `WorkManager.initialize` only once `UserManagerCompat.isUserUnlocked` is true, never
  unguarded in `Application.onCreate`; with a `Configuration.Provider`, nothing may ask for WorkManager before the
  unlock.

An app that sets up WorkManager itself, for its own `WorkerFactory`, removes WorkManager's default initializer from its
manifest, as WorkManager's guide says, and returns `null` for the client's worker:

```kotlin
class MyWorkApplication :
    Application(),
    Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(MyWorkerFactory()).build()
}

class MyWorkerFactory : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? = when (workerClassName) {
        SyncWorker::class.java.name -> SyncWorker(appContext, workerParameters)
        // Every other worker, AmplifyS3Client's included: null lets WorkManager create it.
        else -> null
    }
}
```

## Paths and buckets

An `S3Path` names an object's key:

- `S3Path.fromString("public/photo.jpg")` uses the key exactly as given.
- `S3Path.fromIdentityId { identityId -> "media/$identityId/photo.jpg" }` builds it from the identity ID that
  `identityIdProvider` returns, asked once per operation and shared by its paths.

The samples use paths under `media/<identity ID>/`, which the access rule in
[Amplify Gen 2's default access](#amplify-gen-2s-default-access) grants each signed-in user. If your access rules grant
other paths, change the samples' paths to match.

A key is used as given, never trimmed, and is refused with `AmplifyS3ValidationException` if it is empty, starts with
"/", has an unpaired UTF-16 surrogate, is longer than 1,024 bytes in UTF-8, S3's limit, or has a `.` or `..` path
segment, since the HTTP engine would resolve the segment and send another key than the one signed. A literal `%2E%2E`
is a valid key, sent encoded. A function given to `fromIdentityId` that throws, or returns null, fails the operation
with `AmplifyS3ValidationException`.

An operation uses `clientConfiguration.bucket` unless its options name another: `S3Bucket.fromOutputs("archive")` for
one in `clientConfiguration.buckets`, looked up exactly, or `S3Bucket.fromBucketInfo(S3BucketInfo(name, region))` for
any other. A bucket name or region that is blank or has whitespace or a control character, or a region outside
`[a-z0-9-]`, is refused with `AmplifyS3ValidationException`. The region always comes from the reference, even for the
default bucket's name.

## Uploads and downloads

```kotlin
val upload = storage.uploadFile(
    path = S3Path.fromIdentityId { identityId -> "media/$identityId/photo.jpg" },
    local = File(context.filesDir, "photo.jpg"),
    options = S3UploadFileOptions { contentType = "image/jpeg" }
)
coroutineScope {
    // The latest snapshot, then each change; the flow ends after the last one.
    launch { upload.progress.collect { Log.d(TAG, "${it.state} ${it.fractionCompleted}") } }
    when (val uploaded = upload.result()) {
        is Result.Success -> Log.i(TAG, "Uploaded, ETag ${uploaded.data.item.eTag}")
        is Result.Failure -> Log.w(TAG, "The upload failed: ${uploaded.error}")
    }
}

// A file the app can download again goes to cacheDir, which isn't backed up.
val download = storage.downloadFile(
    path = S3Path.fromIdentityId { identityId -> "media/$identityId/report.pdf" },
    local = File(context.cacheDir, "report.pdf")
)
when (val downloaded = download.result()) {
    is Result.Success -> Log.i(TAG, "Downloaded ${downloaded.data.localFile.length()} bytes")
    is Result.Failure -> Log.w(TAG, "The download failed: ${downloaded.error}")
}
```

The transfer APIs return an `S3Operation` at once and never throw: every error, a validation error included, comes
through `result()`. Any number of coroutines can call `result()`, and from the last snapshot on it returns at once,
also in a cancelled coroutine. `progress` gives the latest snapshot, then each change, and completes after the last
one; it is conflated, so a slow collector skips ahead, but it always gets the last snapshot. `progress` doesn't carry
the result: keep the operation to call `result()`.

- `uploadFile(path, local, options)` sends a file with one PutObject when it is at most `multipartUploadThreshold`
  bytes, and as a multipart upload when it is larger. Server-side encryption goes on the PutObject or the
  CreateMultipartUpload, so it never forces a multipart upload. The file is read in place, from its path, and is checked
  before each attempt after the first, and before each part: that it is still a regular file of the same size and
  modification time, and, where the volume keeps them, the same inode and change time (see
  [Known limitations](#known-limitations)). One that changed, or went away, fails the upload with
  `AmplifyS3LocalFileException`, and a multipart upload is then aborted. Keep the file where it is, unchanged, until the
  upload ends.
- `uploadData(path, data, options)` resolves the key first, then writes the data to a file of its own in the client's
  staging directory, then uploads that file as `uploadFile` does. If the device reports less room than the data needs
  (from API 26, counting the cache the system may clear), it fails with `AmplifyS3LocalFileException` before it writes
  anything. The copy is kept while the upload is paused, across process death too, and deleted once the result is saved.
  The array is read after the call returns, while it is staged: don't change it until the transfer ends. Where the store
  is in memory only, as in a process that doesn't hold the bucket's store, nothing is staged, and the array is read for
  the whole upload.
- `downloadFile(path, local, options)` writes the object, or a range of it, to a hidden file beside `local`, then puts
  it in place with one rename once every byte has arrived, replacing a file or a symbolic link there, not what it points
  to, but never a directory, so a failed download leaves `local` as it was. Before anything is sent, `local`'s directory
  must exist and be writable, its name at most 255 bytes, and an existing file there replaceable; after the first
  response, the volume must have room for the rest, as the larger of `StatFs` and, from API 26,
  `StorageManager.getAllocatableBytes` reports it. Otherwise it fails with `AmplifyS3LocalFileException`. A byte range
  is `S3ByteRange.Closed(0, 1_023)`, both ends included, or `S3ByteRange.From(1_024)`, to the object's end.
- `downloadData(path, options)` returns the bytes in memory; see [downloadData and memory](#downloaddata-and-memory).
  It isn't saved, so it doesn't survive the process: `downloadData` keeps running in the background while the process
  lives; for large or important downloads use `downloadFile`.

Both downloads return the object's bytes as S3 stores them, not decoded for a `Content-Encoding` such as gzip.

The controls return at once, apply in call order across threads, and do nothing once the result is there:

- `pause()`: a download keeps what it has, and continues from there on `resume()`, pinned with `If-Match` to the ETag
  it started with. If the object changed meanwhile, it starts over once for the new version, whose ETag the result's
  item has, and fails with `AmplifyS3ServiceException` if it changes again. An upload's PutObject is stopped and sent
  again from its first byte on `resume()`, though one stopped after its last byte may already be stored, and a versioned
  bucket then keeps both copies; a multipart upload keeps the parts S3 has, and a pause frees its request slots at once.
  Once a download's every byte has arrived, a pause does nothing.
- `cancel()`: `result()` is then a failure with `AmplifyS3CancelledException`, unless the transfer finishes first, as
  when a response had already returned, a CompleteMultipartUpload in flight succeeds, or a download's last rename
  succeeds. A cancelled multipart upload is aborted. Its `result()` returns once its parts' requests have ended, after
  30 seconds at most, and once a CreateMultipartUpload in flight has ended, which a cancel can't stop.
- Cancelling a coroutine that awaits `result()` makes only that call throw `CancellationException`; the transfer goes
  on, unless it is a `downloadData` that nothing else references. A transfer isn't a child of the coroutine that started
  it.

**What keeps an operation and its result.** While anything references an operation, `listTransfers` returns that same
instance for its transfer; a pending `result()` or a `progress` collector counts. A finished `uploadFile`,
`uploadData` or `downloadFile` result is kept until a `result()` call returns it or `listTransfers` hands it out, once,
for 7 days after it finished, and the next cleanup of the bucket's store after that removes it, unless its multipart
upload's abort is still owed, which a later launch's cleanup sends first; collecting `progress` doesn't count. A
`downloadData` that nothing references any more is cancelled once the garbage collector notices, so cancel one you no
longer need.

**Retries.** A request that fails in a way that may pass is sent again after a backoff: up to 3 times, or up to 7 when
S3 asks for fewer requests, such as with 503 `SlowDown`, each backoff a random time below `min(20 s, 0.5 s × 2^(n−1))`
after the nth failure. An expired session token gets one more try at once, and clock skew two. A failure with no
response, such as a refused connection or a failed DNS lookup, counts only if its attempt ran wholly while the app was
visible on a usable network: one while the app is hidden, during a background run too, or as the network goes away,
isn't counted, and the transfer waits, `WAITING`, and tries again once it can, after a backoff of up to 20 s each time.
So a region with no S3 endpoint, whose DNS lookup fails, fails within seconds while the app is visible, and in the
background retries until the app is visible; a real region that isn't the bucket's gets S3's redirect or region error,
and fails at once with `AmplifyS3ServiceException`, in the background too. A multipart upload's CompleteMultipartUpload
has a count of its own, up to 9 retries. One that S3 answers with `NoSuchUpload`, as when an earlier one completed the
upload and its answer was lost, is checked with a HeadObject: an object of the source's size, whose ETag is the one the
upload's parts make, dated no earlier than 15 minutes before the upload started, completes the upload. `InvalidPart`
makes it list the parts once with ListParts, and send the Complete again with S3's ETags. A resume starts every count
again, and a background run's stop counts as no failure.

A bucket's transfers send at most 4 data requests at once (PutObjects, parts and GetObjects), shared fairly; the others
wait, `WAITING`. A request starts only while the app is visible or a background run holds the process, and the device
has a network; until then the transfer waits too.

**Metadata and headers.** An upload's `metadata` is sent as `x-amz-meta-` headers: a value with text other than
printable ASCII as one RFC 2047 encoded word of its UTF-8, which S3 decodes, so it takes about 4/3 of its UTF-8 bytes
plus 12 against S3's 2 KB limit; any other value as given. A value sent as given can't keep spaces at either end, so S3
stores it without them; an encoded one keeps them. Of names that differ only in case, a single PutObject sends only the
first in sorted order, and a multipart upload fails with `AmplifyS3ValidationException` before any request. Metadata
over S3's 2 KB as sent, a name that isn't an HTTP token, a content type that isn't printable ASCII, and a KMS key ID
that is empty or isn't printable ASCII fail so too.
`getProperties` and the downloads return each value as S3 sends it, so a non-ASCII one can come back RFC 2047-encoded.
ASCII is the portable choice.

### downloadFile into shared storage

From API 30 a shared media folder takes only files of its media type: `Pictures/` refuses a name that isn't an image's,
and `Download/` takes any. The hidden file beside `local` keeps `local`'s extension last, so it is of the same type,
and a name a folder refuses fails with `AmplifyS3LocalFileException` before any request. A file another app created
there can't be replaced, and fails so too. Below API 30, a path in a shared folder needs `WRITE_EXTERNAL_STORAGE`,
declared with `android:maxSdkVersion="29"` and granted at run time, and on API 29 also
`android:requestLegacyExternalStorage="true"`, or the download fails with `AmplifyS3LocalFileException`: without them,
download into an app-specific directory and copy the file in with MediaStore. A file written by path doesn't appear in
MediaStore's listings until it is scanned:

```kotlin
/** Downloads into [local] in a shared folder, such as Download/, then has MediaStore list it. */
suspend fun downloadToSharedStorage(context: Context, storage: AmplifyS3Client, local: File) {
    val download = storage.downloadFile(S3Path.fromIdentityId { identityId -> "media/$identityId/report.pdf" }, local)
    if (download.result() is Result.Success) {
        // A file written by path stays out of MediaStore's listings until it is scanned.
        MediaScannerConnection.scanFile(context, arrayOf(local.path), null, null)
    }
}
```

Don't read `local` while a download may be replacing it: read it once `result()` returns.

### downloadData and memory

`downloadData` holds the object, or the range, in one `ByteArray` on the app's heap. It fails with
`AmplifyS3ValidationException` before allocating, for an object or range larger than half of `Runtime.maxMemory()` or an
eighth of the device's RAM, whichever is less, and fails so too when the app runs out of memory during the download. The
ceiling is per download: the arrays of downloads running at once, up to four per bucket, and of paused ones add up, and
can still fill the heap. Use `downloadFile` for larger objects: it streams to a file. The ceiling on the emulators
measured:

| Device | `Runtime.maxMemory()` | Ceiling |
|---|---|---|
| 2.5-4 GB of RAM | 192 MiB (48 MiB on the API 24 image) | 96 MiB (24 MiB) |
| 2.5-4 GB of RAM, `largeHeap` | 576 MiB | 288 MiB |
| 1 GB of RAM | 192 MiB; 336 MiB with `largeHeap` | 96 MiB; about 120 MiB |

- On devices with about 1 GB of RAM the system can kill the app while it holds a large download, with no error: on two
  1 GiB emulator images (API 30 and 34), from 189 and 320 MiB. An app that uses more memory itself is killed sooner.
- A response with neither `Content-Length` nor `Content-Range` grows its array by doubling, holding two arrays at once
  while it does, so it may fail above a third of the ceiling. S3 always sends the length; other endpoints may not.
- Near its limit, the heap has nothing left for the rest of the app, and an `OutOfMemoryError` can then hit any thread.
  The ceiling keeps half of the heap free of any one download.
- Measured on emulators only (API 24, 30 and 34, with 1 and 4 GB of RAM), with the app visible: not on API 29, physical
  devices, Android Go builds, or a hidden app, which the system kills sooner.

## URLs, properties, lists, removal and copy

```kotlin
val photo = S3Path.fromIdentityId { identityId -> "media/$identityId/photo.jpg" }

// A URL that anyone who has it can use to download the object for an hour, or until the credentials that signed
// it expire, if that is sooner.
val url = storage.getUrl(photo, S3GetUrlOptions { expires = 1.hours })

val properties = storage.getProperties(photo)

val photos = S3Path.fromIdentityId { identityId -> "media/$identityId/photos/" }
val page = storage.list(photos, S3ListOptions { pageSize = 100 })
val everything = storage.listAll(photos)

// NonCancellable keeps each outcome when the caller may be cancelled: S3 may have made the change anyway.
val removed = withContext(NonCancellable) { storage.remove(photo) }
val removedMany = withContext(NonCancellable) {
    storage.removeMany(
        listOf(
            S3Path.fromIdentityId { identityId -> "media/$identityId/a.jpg" },
            S3Path.fromIdentityId { identityId -> "media/$identityId/b.jpg" }
        )
    )
}

val copied = withContext(NonCancellable) {
    storage.copy(
        source = S3Path.fromIdentityId { identityId -> "media/$identityId/a.jpg" },
        destination = S3Path.fromIdentityId { identityId -> "media/$identityId/copy-of-a.jpg" }
    )
}
```

Each returns a `Result`, `Result.Success` or `Result.Failure` with an `AmplifyS3Exception`, and throws only
`CancellationException`, when its coroutine is cancelled. A cancel stops the request in flight, but S3 may already have
carried out a change: call `remove`, `removeMany` or `copy` in `withContext(NonCancellable)` to keep the outcome.

| API | What it does |
|---|---|
| `getUrl` | Presigns a GET or PUT URL, valid for `expires` or `defaultUrlExpiration`. It sends nothing, except one HeadObject for a GET with `validateObjectExistence`. Anyone who has the URL can use it until `expiresAt`, so treat it as a secret. It stops working when the credentials that signed it expire, even before `expiresAt`: Cognito's guest credentials last an hour. A PUT URL signs only the host, so the uploader may send any content type |
| `getProperties` | One HeadObject: the size, last-modified date, ETag, content type, metadata and version ID |
| `list` | One ListObjectsV2 page of the objects whose keys start with the path, used as given: "photos/" lists what is under that folder, and "photos" also lists "photos2/a.jpg". A directory bucket takes only a prefix that ends in "/", and only "/" as `S3SubpathStrategy.Exclude`'s delimiter: S3 refuses others with `AmplifyS3ServiceException`. An empty prefix is refused; `s3Client` lists a whole bucket. Keys come back decoded. A prefix may have the `.` and `..` segments a key may not, so `list` can return a key that the other APIs refuse. `pageSize`, from 1, counts the subpaths `S3SubpathStrategy.Exclude` groups as well as the objects. Pass `nextToken` to read the next page |
| `listAll` | Every page, held in memory, with no page size: to read a large prefix a page at a time, use `list`. The pages are separate requests, so the listing isn't a snapshot. An endpoint that repeats a token, or marks a page truncated without one, fails the call with `AmplifyS3UnknownException` |
| `remove` | One DeleteObject. A missing object is success, as S3 answers it. A cancel, a network failure or a call timeout can hide a removal S3 made. In a versioned bucket S3 adds a delete marker and keeps the versions; with versioning suspended it deletes the null version. Deleting a version takes `s3Client` |
| `removeMany` | DeleteObjects in batches of up to 1,000 keys, in order, sent as given, duplicates included. S3 reports a missing object removed, and adds a delete marker per key in a versioned bucket. A key with a character XML 1.0 can't carry, such as U+0001, is refused: `remove` deletes it. A key with a `.` or `..` segment is refused too, and only `s3Client.deleteObjects` removes it. The call fails only when no batch's outcome is known, before any request or when the first batch fails as a whole: a later batch that fails as a whole puts its keys in the result's `failures`, and the keys never sent in `unsentPaths`, and retrying both is safe. A server that ignores `Quiet` false, or changes the keys it echoes, can leave a key in neither list |
| `copy` | One CopyObject, done by S3, of a source up to 5 GiB, sent to the destination's region; a larger one needs UploadPartCopy through `s3Client`. It copies the content type and metadata, and in a general purpose bucket the tags and annotations, but not the storage class, encryption or ACL, and S3 bills each annotation it copies as a PUT. A directory bucket holds no annotations, and S3 refuses to copy a tagged source into one, with `AmplifyS3ServiceException`. The source's region isn't used. A copy onto its source, by bucket name and key, and a source bucket given as an ARN are refused with `AmplifyS3ValidationException`: name an access point by its alias |

## Transfers across process death

`uploadFile`, `uploadData` and `downloadFile` save each transfer in its bucket's transfer store: once its key is known,
and as it pauses, resumes and ends, with a download's bytes checkpointed at most once per 8 MiB and a multipart
upload's parts as S3 takes each. When the system ends the process, WorkManager starts it again for the bucket's
background work, the client created in `Application.onCreate` reads the store, and the transfers go on.

**Call `listTransfers` at launch for each bucket the app transfers in,** and handle what it returns:

```kotlin
/** At launch, once per bucket: earlier processes' transfers, and the results that no handle got. */
suspend fun handleSavedTransfers(storage: AmplifyS3Client, bucket: S3Bucket?) {
    val transfers = when (val listed = storage.listTransfers(S3ListTransfersOptions { this.bucket = bucket })) {
        is Result.Success -> listed.data
        is Result.Failure -> {
            // The store can't be read now, or WorkManager isn't initialized: the next call tries again.
            Log.w(TAG, "Couldn't list the saved transfers: ${listed.error}")
            return
        }
    }
    coroutineScope {
        for (transfer in transfers) {
            // A finished transfer's result is there at once, and is listed only once: handle each.
            when (val kind = transfer.kind) {
                is S3Transfer.Kind.Upload -> launch { onUpload(transfer, kind.operation.result()) }
                is S3Transfer.Kind.Download -> launch { onDownload(transfer, kind.operation.result()) }
                else -> Unit
            }
        }
    }
}
```

What a call returns, oldest first:

- Every `uploadFile`, `uploadData` and `downloadFile` transfer of the bucket that hasn't finished: this process's, and
  those in the store, whichever process started them. A transfer whose operation the app still references comes back as
  that same instance, and calls made at once agree on a new one. A transfer is listed once its key is known. Each
  `S3Transfer` has its `kind` with its operation, the key as `path`, the `bucket`, the `localFile` (null for
  `uploadData`), `createdAt`, and the operation's `transferId`. A `downloadData` is never listed.
- **Each finished transfer whose result no operation returned,** such as one that WorkManager finished while no
  operation existed, or one whose operation only a `progress` collector held, **is listed once,** with an operation
  whose `result()` holds the result at once. It is handed out as the call returns to its caller: a caller cancelled
  before then hands out nothing, and the results wait for the next call, but one cancelled after, as under
  `withContext`, `withTimeout` or `async`, loses them. So call it directly in the coroutine that uses the list, and
  handle or keep what each call returns. A result no call lists is kept for 7 days after it finished, and the next
  cleanup after that removes it (below), unless its multipart upload's abort is still owed, which a later launch's
  cleanup sends first. Of the results whose operations the app let go of, at most 1,000 are kept in memory per bucket,
  earlier processes' included; past that, they wait in the store for a later launch.
- The call fails with `AmplifyS3TransferException` if the store can't be opened now, and with
  `AmplifyS3ConfigurationException` while WorkManager isn't initialised. A store this version of the client refuses,
  as one a newer version wrote, or one another process holds, lists this process's transfers only, and the client logs
  why, once per bucket.

What happens to the transfers in the store:

- **They go on without a `listTransfers` call:** a client's construction reads its buckets' stores, in the process
  that runs WorkManager's workers once the device has been unlocked, and so do WorkManager's background run and a
  process's first persisted transfer or `listTransfers` for the bucket; the call is for their operations and results.
  A running transfer starts its attempt again: a PutObject from the file's first byte, so one that S3 stored just
  before the process died is written again (see [Known limitations](#known-limitations)), a download from its last
  checkpoint with `If-Match` (a download whose hidden file is missing, or holds no pinned bytes, from the first), and a
  multipart upload after a ListParts, whose parts win over the saved ones. A paused transfer stays paused until
  `resume()`, except a multipart upload that S3 gave an upload ID: it is checked with ListParts once the store is read,
  paused or not. One that S3 has every part of completes without its file, as below, and one that S3 no longer has
  completes or fails with `AmplifyS3NotFoundException`, as a HeadObject decides.
- **They take the credentials of one client of their bucket in the process:** the first that started a transfer or
  listed transfers in the bucket, or was created after the process first read the bucket's store, else the first created
  for the bucket, never a closed one. A client created in `Application.onCreate` reads the store as it is built, so the
  saved transfers that run take its credentials then, as does a paused multipart upload that S3 gave an upload ID, for
  its ListParts: a `listTransfers` call made later doesn't choose their client, and of clients created one after the
  other, timing decides, not the order. Any other paused one takes a client's credentials only at its `resume()`, by the
  same order, so a client that has since started a transfer, listed transfers, or been created for the bucket comes
  before the `Application.onCreate` one, unless that one listed first, as the launch-time call does. A transfer keeps
  that client's credentials provider, and the `configureClient` settings that reach transfers, such as its endpoint and
  TLS settings, for the rest of the transfer, and an upload takes its `progressStallTimeout`, unless the upload set its
  own. The store records no client or identity, so with several identities on one bucket a transfer can take another
  identity's credentials: a guest's client created first can take a signed-in user's upload to `private/<identity ID>/`,
  which then fails with access denied, or complete a guest's transfer as a user. Keep one identity per bucket's
  transfers: before a client's identity signs out, cancel its transfers, and don't expect another identity's client to
  resume them (see [Signing a user out](#signing-a-user-out)).
- An `uploadFile` upload whose file isn't the file it started with, or is now a directory or another kind of file, fails
  with `AmplifyS3LocalFileException`, paused or not, and one whose file is missing fails so too, unless it is paused:
  that one stays paused, since a file on an SD card or a USB drive that isn't mounted may come back, and `resume()`
  fails it only if the file is still missing then. An `uploadData` upload's staged copy is checked when the upload next
  sends: once the store is read if it isn't paused, at `resume()` if it is. A multipart upload that S3 has every part of
  still completes, paused or not, without its file or staged copy: a changed or missing one doesn't fail it.
- A transfer that isn't paused, has no multipart upload ID, and was last saved more than 7 days before, fails with
  `AmplifyS3TransferException` ("The upload had not run for more than 7 days, so it was stopped.", or the download's)
  instead of starting again. A paused transfer, a download putting its file in place, and a multipart upload that S3
  gave an upload ID, which ListParts, a HeadObject and the file's check decide, are never failed for their age. These
  7 days, and the 7 days a result or an owed abort is kept for, follow the device's clock.
- A transfer this version of the client can't go on from, such as a multipart upload whose saved part size it would now
  split differently, fails with `AmplifyS3TransferException` and is listed once as a finished one; a multipart upload's
  abort is left to cleanup.
- **Cleanup** runs once the store is read and a client is available, and again, from a new read of the store, after
  every 24 hours the process has been awake while the store has records: on a device that mostly sleeps, that can be
  days by the clock. It sends the aborts that earlier processes owed with that client's credentials, which its
  `close()` doesn't stop, at most 4 at a time with the transfers' own: one that S3 answers with `NoSuchUpload` is done,
  and one refused with access denied, or still failing 7 days after its upload was last saved, is given up, its parts
  left to the bucket's lifecycle rule. It deletes the results that no call had listed 7 days after they finished, the
  hidden files of downloads that failed or were cancelled, and whatever the staging directory holds that no unfinished
  transfer needs, and it checks the files of the `uploadFile` uploads it read, as above. A store kept in memory only is
  never cleaned up.

If the store can't be opened, `listTransfers` fails, new transfers run in memory only, and a later need opens the store
again: the first after the device's first unlock, for a direct-boot app that tried before it (but see the direct-boot
rule in [The app's rules](#the-apps-rules)), else one 30 seconds or more later. A transfer the store can't save runs
on in memory only. If SQLite finds the store damaged, the client renames its files with a `.corrupt` suffix,
keeping one generation, and starts an empty store: its transfers are lost, and their multipart uploads are left to the
lifecycle rule.

## In the background

The client keeps one WorkManager work per bucket and region enqueued while that bucket has a transfer that can run: its
unique name is `amplify-s3-hold-<hash>`, its tags are `amplify-s3` and `amplify-s3-<hash>`, it needs a network, and
each run holds the process while the transfers go on, ending 5 seconds after nothing can run. A run with saved
transfers but no client of their bucket waits 10 seconds from its start for one, then ends so as to retry (see
[The app's rules](#the-apps-rules)); one that finds a store file it can't read, with nothing else to run, ends so at
once. It shows no notification: on Android 12 and later its first run is expedited, falling back to a regular job once
the app's quota is spent, and a run again after a stop never is. A `downloadData` counts for it only while the app isn't
visible. An upload's `progressStallTimeout` counts only while one of its requests runs, not while it waits, `WAITING`,
for a request slot, a run or a network. The client starts no foreground service.

How long one background run can last:

| | Expedited run | Regular run |
|---|---|---|
| Android 11 and below | none (not used) | 10 minutes |
| Android 12 to 14 (measured on 12 and 14) | 3-30 minutes | 10-30 minutes |
| Android 15 | 3-10 minutes | 10-30 minutes |
| Android 16 | 3-10 minutes | 10-20 minutes, less as its quota is spent |

The upper bounds are JobScheduler's limits on an idle device; a busy device may stop runs at the lower bound. A stop
saves what each transfer has and stops no request: requests in flight run on, and new ones wait for the next run. **A
single PUT or part that takes longer than one window can't finish in the background,** so size
`multipartUploadThreshold` and `multipartUploadPartSize` for your users' upload speed: at 1 Mbit/s, 5 MiB takes about
42 seconds.

- **Doze, battery saver and standby buckets.** On Android 12 and later, the first background run, expedited, kept
  transferring through Doze, battery saver and the standby buckets (measured on Android 14 and 16). Later runs, and
  every run on Android 11 and below, pause within a fraction of a second, with the transfers `WAITING`: in Doze until it
  ends, under battery saver until it is off, in the restricted bucket until the app is opened, and in less active
  buckets for up to about 30 minutes after each run ends. They go on within seconds once that clears (0.02-3.6 s
  measured).
- **Data Saver.** On a metered network, background transfers stop within milliseconds, expedited ones too, and wait
  until Data Saver is off or the app is opened (both measured). Unmetered Wi-Fi isn't affected.
- **Freezes,** on Android 14 and below where the device freezes cached apps (no freezer exists before Android 11), when
  no background run is attached: a PutObject or part frozen longer than S3's idle timeout fails at the thaw with S3's
  `RequestTimeout`, uncounted, and starts again from its first byte; a connection frozen longer than 30 seconds may be
  dropped at the thaw. On Android 15 and later the network is cut first.
- **Reboots.** Transfers go on a few seconds after the user first unlocks the device (3-7 s measured), not before. After
  an abrupt restart, a crash or a battery pull, within about 10 seconds of background transfers starting, they go on
  only when the app next starts.
- **Process death.** When the system ends the app mid-transfer, WorkManager starts it again: within milliseconds on
  Android 14 and 16, and about 30 seconds later on Android 7 and 11, or within about 3 seconds on 7 if the work's job
  hadn't started yet, as in the first 1-5 seconds after its enqueue (emulators, killed with a SIGKILL of the app's
  own, as a low-memory kill sends; a real low-memory kill wasn't measured). After a restart within seconds, WorkManager
  holds the work back for its backoff (25-47 s measured), and the client's construction in `Application.onCreate` asks
  for it to run now, so the background run starts at once, or about 30 seconds later if WorkManager is initialised
  after the client is built; after a restart 30 seconds on, the work is due, and WorkManager runs it. The client then
  goes on with the transfers.
- **A failed multipart upload's abort** can still be in flight, or waiting to be sent again, when a run ends 5 seconds
  after the upload's parts end: the record keeps the upload ID, and cleanup sends the abort.
- **Force stop.** Force-stopping the app cancels its background work until the user opens it again, the platform's rule
  (not measured on a device).

## Permissions and the lifecycle rule

The credentials need these actions, on the object's ARN, or on the bucket's for a list:

| API | Actions |
|---|---|
| `uploadFile`, `uploadData` | `s3:PutObject`, which covers a multipart upload's CreateMultipartUpload, UploadPart and CompleteMultipartUpload. A multipart upload also needs `s3:AbortMultipartUpload` and `s3:ListMultipartUploadParts`, and `s3:GetObject` for the HeadObject that checks an upload S3 no longer has, on the user's own path only (below). With SSE-KMS and a customer managed key, `kms:GenerateDataKey`, and `kms:Decrypt` for a multipart upload |
| `downloadFile`, `downloadData`, `getProperties` | `s3:GetObject`. Without `s3:ListBucket` too, S3 answers a missing object with 403, `AmplifyS3AccessDeniedException`, rather than 404. With SSE-KMS and a customer managed key, `kms:Decrypt` |
| `getUrl` | None to sign. The URL's request needs `s3:GetObject` for GET and `s3:PutObject` for PUT, for the credentials that signed it; `validateObjectExistence` needs `s3:GetObject`. With SSE-KMS and a customer managed key, a GET URL's request also needs `kms:Decrypt` on the object's key, and a PUT URL's `kms:GenerateDataKey` on the bucket's default key |
| `list`, `listAll` | `s3:ListBucket` on the bucket, for the prefix |
| `remove`, `removeMany` | `s3:DeleteObject` |
| `copy` | `s3:GetObject` on the source and `s3:PutObject` on the destination. For a tagged or annotated source, S3's documentation also asks for `s3:GetObjectTagging` and `s3:GetObjectAnnotation` on it, and `s3:PutObjectTagging` and `s3:PutObjectAnnotation` on the copy, which Amplify's storage access rules don't grant (not checked from this client). With SSE-KMS and a customer managed key, `kms:Decrypt` on an encrypted source's key and `kms:GenerateDataKey` on the key the copy is encrypted with |

### Amplify Gen 2's default access

Amplify Gen 2's storage access rules (`defineStorage`'s `access`) grant `s3:GetObject`, `s3:ListBucket`, `s3:PutObject`
and `s3:DeleteObject`, and nothing else. Every upload larger than `multipartUploadThreshold`, 5 MiB by default, is a
multipart upload, which needs two more. S3 lets the principal that started a multipart upload abort it and list its
parts by default, but not another principal, as when a later process sends the abort with another client's credentials.
Where S3 refuses:

- **`s3:AbortMultipartUpload`.** Without it, a cancelled or failed multipart upload's parts stay in S3, where they are
  stored and billed, until a lifecycle rule removes them. `result()` doesn't wait for the abort, which retries on its
  own count. An abort that S3 refuses with access denied, as it does without this permission, isn't sent again. One
  that fails otherwise leaves the upload ID in the record, and cleanup sends it again, at the next launch, or 24 hours
  on once a `result()` call or a list has taken its result, until S3 answers, or for 7 days after the upload was last
  saved, but not for an upload that ran in memory only, as where another process held the store or the store couldn't
  save it. The lifecycle rule removes what is left.
- **`s3:ListMultipartUploadParts`.** Without it, an earlier process's multipart upload goes on from the parts saved in
  the store. One whose CompleteMultipartUpload S3 carried out while the answer was lost sends it again; S3 answers that
  it no longer has the upload, and a HeadObject decides, by the rule in [Uploads and downloads](#uploads-and-downloads).
  That needs `s3:GetObject`: on a path that the app may write but not read, such an upload fails with
  `AmplifyS3NotFoundException` though its object exists.

Grant both on the paths the app uploads to. Where the app may write but not read, grant `s3:GetObject` too, but only on
a path that holds the user's identity ID, so each user reads only their own objects; never on a path users share. For a
Gen 2 backend whose users upload under `media/{entity_id}/`, with this access rule in `amplify/storage/resource.ts`:

```ts
import { defineStorage } from '@aws-amplify/backend';

export const storage = defineStorage({
  name: 'myProjectFiles',
  access: (allow) => ({
    'media/{entity_id}/*': [allow.entity('identity').to(['read', 'write', 'delete'])],
  }),
});
```

grant them in `amplify/backend.ts`:

```ts
import { defineBackend } from '@aws-amplify/backend';
import { Policy, PolicyStatement } from 'aws-cdk-lib/aws-iam';
import { auth } from './auth/resource';
import { storage } from './storage/resource';

const backend = defineBackend({ auth, storage });
const { bucket, cfnResources } = backend.storage.resources;

// Abort, and list the parts of, the signed-in user's own multipart uploads.
const multipartUploadPolicy = new Policy(backend.storage.stack, 'MultipartUploadPolicy', {
  statements: [
    new PolicyStatement({
      actions: ['s3:AbortMultipartUpload', 's3:ListMultipartUploadParts'],
      resources: [bucket.bucketArn + '/media/${cognito-identity.amazonaws.com:sub}/*'],
    }),
    // Only where the rule gives `write` without `read`; never on a path that users share.
    new PolicyStatement({
      actions: ['s3:GetObject'],
      resources: [bucket.bucketArn + '/media/${cognito-identity.amazonaws.com:sub}/*'],
    }),
  ],
});
backend.auth.resources.authenticatedUserIamRole.attachInlinePolicy(multipartUploadPolicy);
```

Create the policy in the storage stack and attach it to the role, as here: a statement added with
`addToPrincipalPolicy` would make the auth and storage stacks depend on each other, which CloudFormation can't deploy.
For paths that guests upload to, create a policy the same way with only the first statement, on the guests' paths, and
attach it to `backend.auth.resources.unauthenticatedUserIamRole`. Guests share their paths, so leave `s3:GetObject` out.

### The lifecycle rule

Give the bucket an `AbortIncompleteMultipartUpload` lifecycle rule. It removes the parts of the multipart uploads that
nothing completes or aborts: one whose abort failed or wasn't allowed, or one whose app was uninstalled before the
upload ended. S3 counts the days from when the upload started, and a paused upload is no exception: once the rule has
removed it, the upload fails with `AmplifyS3NotFoundException`, when it resumes or at the next launch's check, and must
start again. So pick at least as many days as the app lets an upload stay paused. In the Gen 2 backend above:

```ts
// Replaces any lifecycle configuration set on the bucket before.
cfnResources.cfnBucket.lifecycleConfiguration = {
  rules: [
    {
      id: 'abort-incomplete-multipart-uploads',
      status: 'Enabled',
      abortIncompleteMultipartUpload: { daysAfterInitiation: 7 },
    },
  ],
};
```

## The credentials provider

The client asks the credentials provider to sign every request, unless `configureClient` sets a credentials provider of
its own, which then signs them. It asks from several coroutines at once, since a bucket's transfers send up to 4 data
requests at a time beside the app's own calls, and doesn't serialize the calls, so **the provider must be safe to call
concurrently, and must not block:** it can be called on the main thread, so suspend instead. Amplify Auth's
`CognitoCredentialsProvider` is safe. The identity ID provider has the same rules, and is asked once per operation that
has an `S3Path.fromIdentityId` path.

A transfer keeps the provider of the client that started it until it ends, also once that client is closed. A
transfer read back from the store takes the provider and `configureClient` settings of a client of its bucket in the
process, as [above](#transfers-across-process-death).

A failure of either provider, even its own `CancellationException` while the operation isn't cancelled, is
`AmplifyS3CredentialsException`, with what it threw as the cause, except in a result read back from the store. A
credentials provider set in `configureClient` fails so only with the SDK's `CredentialsProviderException` or
`IdentityProviderException`, and its `ConfigurationException` is `AmplifyS3ConfigurationException`.

## Signing a user out

`close()` stops the client from starting anything, but not what it started: its transfers run on with its credentials
provider until they end, and their operations keep working. A paused transfer that no operation references keeps the
closed client's credentials while the bucket's transfers stay in the process, for any client of the bucket to list and
resume, whenever that client was created. And a client whose identity signs out should leave no transfer for another
identity's client to go on with. So when a user signs out, cancel the transfers of the client's buckets, wait for each
to end, sign out, then close the client:

```kotlin
/** Cancels the transfers in [buckets] and waits for each to end; cancelling the caller doesn't stop it halfway. */
suspend fun cancelTransfers(storage: AmplifyS3Client, buckets: List<S3Bucket?>) = withContext(NonCancellable) {
    val operations = buckets.flatMap { bucket ->
        when (val listed = storage.listTransfers(S3ListTransfersOptions { this.bucket = bucket })) {
            is Result.Success -> listed.data
            is Result.Failure -> throw listed.error
        }
    }.mapNotNull { transfer ->
        when (val kind = transfer.kind) {
            is S3Transfer.Kind.Upload -> kind.operation
            is S3Transfer.Kind.Download -> kind.operation
            else -> null
        }
    }
    operations.forEach { it.cancel() }
    // Each was cancelled above, so this waits only for the slowest to end.
    operations.map { async { it.result() } }.awaitAll()
}

/** Cancels the user's transfers, signs the user out, then closes the client and creates the next one. */
suspend fun signOut(app: MyApplication) = withContext(NonCancellable) {
    // NonCancellable, so that cancelling the caller can't stop the sign-out halfway.
    val storage = app.storage
    cancelTransfers(storage, listOf(null, S3Bucket.fromOutputs("archive")))
    val result = suspendCoroutine { continuation -> Amplify.Auth.signOut { continuation.resume(it) } }
    // Still signed in, and the client is still open: calling this again retries.
    check(result is AWSCognitoAuthSignOutResult && result.signedOutLocally) { "The sign-out failed." }
    storage.close()
    app.storage = app.createStorage()
}
```

If a `listTransfers` call fails, `cancelTransfers` throws before it cancels anything, and nothing is signed out or
closed. Awaiting each `result()` delivers each result, so the next client's `listTransfers` doesn't list the transfer,
and a finished transfer's result is there at once. A cancelled multipart upload's `result()` returns once its parts'
requests have ended, after 30 seconds at most. A cancel can't stop a CreateMultipartUpload or CompleteMultipartUpload
in flight, or the HeadObject that checks an upload S3 no longer has: `result()` waits for that request, and the upload
completes if the Complete succeeds or the HeadObject finds its object. With no network, or while the app is hidden with
no background run, a cancel doesn't stop a CompleteMultipartUpload or HeadObject that was already waiting for the
network either: `result()` returns once it is sent and answered, and the upload may still complete, so `cancelTransfers`
can wait for the network. Cancel the operations the app holds too: a transfer that has just started is listed only once
its key is known.

`listTransfers` returns every transfer of the bucket, whichever client started it, so the sample is right only when one
identity's clients use the bucket. With several identities' clients on one bucket, cancel only the user's, picked by
`path`: for example those under `media/<identity ID>/`, with the identity ID read before the sign-out. A transfer under
a path that users share can't be told apart. Hand the other transfers the calls return to the code that handles them
at launch, since a finished one is listed only once.

What still runs once that returns:

- A cancelled multipart upload's AbortMultipartUpload, which nothing waits for. If it fails, as when the user's
  credentials are gone by then, cleanup sends it again, at the next launch or 24 hours on, with the credentials of a
  client of the bucket then, until S3 answers access denied, or for 7 days after the upload was last saved, but not for
  an upload that ran in memory only. Under access rules that give each identity only its own paths, as
  `media/{entity_id}/` does, another identity's credentials, or a guest's, are refused, so let the abort finish before
  another identity signs in; else the [lifecycle rule](#the-lifecycle-rule) removes what is left.
- An earlier process's abort that cleanup had queued with the client, sent with its credentials when its turn comes.
  One that fails stays owed, as above.
- A request API call that had started when `close()` was called, which runs to its end. One made at about the same time
  either does the same or fails with the closed error.

Close clients you are done with: until the garbage collector collects it, an unclosed client's credentials can still
resume saved transfers. One that it collects without `close()` counts as closed from then on: no saved transfer takes
its credentials, but the transfers it started, and the aborts cleanup queued with it, keep them, as a closed client's
do, and its SDK clients close only after those end, or never if none outlives it.

## Files the client keeps

| | |
|---|---|
| Where | `noBackupFilesDir/amplify-s3/`: never backed up, nor moved by a device-to-device transfer. Nothing is created before the first need |
| For each bucket and region | The transfer store, `awss3transfer_<hash>.db`, an SQLite database with its `-wal` and `-shm` files, or a `-journal` file where the file system can't use WAL, and its lock file, `awss3transfer_<hash>.db.lock`; and the staging directory `<hash>/`, with each `uploadData` transfer's copy, `<transfer ID>.data`. `<hash>` is 16 hexadecimal digits of a SHA-256 of the bucket's name and region. A write to the store survives the process's end; a power loss or an OS crash can undo its latest writes, as SQLite's WAL mode with `synchronous = NORMAL` allows, but not with a `-journal`, which syncs every write |
| In the store | For each transfer: its kind and state, the object key, the local file's path, size, modification and change times, inode and device, the content type, metadata, server-side encryption and KMS key ID, the byte range, a download's checkpoint and ETag, a multipart upload's upload ID and its parts' ETags, the result's fields, and the last error's class, texts, and S3's status and code. No credentials, presigned URLs or identity IDs, except as part of an object key |
| Beside a download's `local` | Its hidden file, `.<stem>.amplify-s3-<transfer ID>.<extension>`, where `<stem>` and `<extension>` are `local`'s name before and after its last dot (checked on API 30, 34 and 36), or `.<name>.amplify-s3-<transfer ID>.part` for a name with no extension; `.amplify-s3-<transfer ID>.<extension>`, then `.amplify-s3-<transfer ID>.part`, where a name would be over 255 bytes; each with `-<n>` after the ID once the download has started again because it could no longer open its file, as after a device crash. The hidden file is deleted before the record that names it. It is backed up with its directory, as `filesDir` and `getExternalFilesDir` are by default, so a paused download's file can be restored on a new device without the record that names it: download large or re-downloadable files into `cacheDir` or `noBackupFilesDir` |

A hidden file can be left behind: by a transfer that ran in memory only, if the process dies; in a shared folder after a
device crash, owned by no app (see [Known limitations](#known-limitations)); and in a shared folder after the app is
uninstalled, since the store that names it goes with the app.

## Errors and privacy

Every error is an `AmplifyS3Exception`, returned in a `Result.Failure` or an operation's `result()`, except
`CancellationException` when the calling coroutine is cancelled.

| Class | When |
|---|---|
| `AmplifyS3AccessDeniedException` | S3 refused the request: HTTP 401, a 403 other than for an archived object, or a code that rejects its credentials. A HEAD's error has no body, so a HEAD that S3 refuses with 400, as for an expired session token, is `AmplifyS3ServiceException` |
| `AmplifyS3CredentialsException` | The credentials or identity ID provider failed, or returned an empty identity ID; the cause is what it threw |
| `AmplifyS3NotFoundException` | HTTP 404: no such key, bucket or multipart upload |
| `AmplifyS3ServiceException` | Any other S3 or HTTP error, such as a server error, a redirect, a region mismatch, an archived object, or a download's object that changed twice |
| `AmplifyS3ValidationException` | An invalid input: a configuration value, an option, a path, a local file path, a bucket reference, a range or a header; or a `downloadData` object too large for memory |
| `AmplifyS3LocalFileException` | A local file is missing, unreadable or unwritable, has no room, or is refused by its folder, or an upload's source changed |
| `AmplifyS3TransferException` | An upload stalled, a saved transfer had not run for more than 7 days or can't go on, or `listTransfers` couldn't open the store. A store that can't be read or written fails no transfer: it runs on in memory |
| `AmplifyS3CancelledException` | `S3Operation.cancel()` stopped the transfer |
| `AmplifyS3ConfigurationException` | Invalid set-up: an `amplify_outputs` that can't be read, an SDK client that can't be built, endpoint rules, a closed HTTP engine, no identity ID provider, acceleration on a bucket name with a dot or an upper-case letter, a closed client, or WorkManager not initialised |
| `AmplifyS3UnknownException` | Anything else, including a request that got no HTTP response on its last attempt, an error response whose body isn't XML, and a refused TLS certificate |

`statusCode` and `s3ErrorCode` give S3's HTTP status and error code, such as `NoSuchKey` or `SlowDown`, for access
denied, not found and service errors, and are null otherwise. The SDK reports a 200 whose body is S3's error as 500, and
a 404 without a body as `NotFound`.

No exception's `message`, `recoverySuggestion` or `toString()` holds S3's message, an object key, a path, an identity ID
or a URL, so they are safe to log. The `cause` is a redacted record of the SDK or I/O error underneath, which keeps its
class, the SDK's status, code and request IDs, and its stack trace, but never its message; or the error that the app's
own provider threw. An error read back from the store, as a finished transfer of an earlier process has, keeps only its
class, its texts and S3's status and code. The one place S3's text reaches the app is `removeMany`'s `failures`, whose
`message` is S3's message for the key.

## Escape hatch and logging

`s3Client` is the SDK's `S3Client` for `clientConfiguration.region`, with `configureClient` applied. Use it for what the
client doesn't wrap, such as listing a whole bucket, page by page (`listObjectsV2Paginated` is in
`aws.sdk.kotlin.services.s3.paginators`):

```kotlin
val keys = mutableListOf<String>()
storage.s3Client.listObjectsV2Paginated { bucket = "my-app-media" }.collect { page ->
    keys += page.contents.orEmpty().mapNotNull { it.key }
}
```

That works only for a bucket in `clientConfiguration.region`, and with credentials that may list it without a prefix,
which Amplify's storage access rules never grant. `close()` doesn't close `s3Client`, and the client's own requests use
copies of it, so close it at most once, and only when the app is done with it.

`configureClient` runs once, in the constructor, after the region, the credentials and S3 Express session auth (off)
are set, and before the client adds its user agent. Changing the region or turning on acceleration there fails with
`AmplifyS3ValidationException`. An endpoint comes only from `configureClient`: the `aws.endpointUrlS3` system property
and the environment are ignored. Its retry settings, attempt and call timeouts apply to the request APIs, not to
transfers, which retry and time out by the client's own rules. Its log mode applies to the request APIs and to a
transfer's CreateMultipartUpload, CompleteMultipartUpload, AbortMultipartUpload, ListParts and HeadObject, not to the
requests that carry an object's bytes. Its interceptors don't run for `getUrl`'s presigned URLs. Its TLS settings, such
as a certificate pinner on its HTTP engine, reach every request, the transfers' included: a refused certificate fails a
transfer at once, as does an HTTPS-intercepting proxy, a wrong certificate or a stale pin.

The client logs through `AmplifyLogging`, under the name `AmplifyS3Client`. Most lines are debug, and no line above
debug holds an object key, a local path, an identity ID, a URL or S3's message. Warnings mark what the app may want to
know: a URL signed, or a `defaultUrlExpiration` set, for longer than S3 accepts; a transfer store that can't be opened,
read or written, that another process holds or a newer version wrote, so that the client keeps its transfers in
memory, that was damaged and replaced, or that can't use WAL, and a record or part in it that couldn't be read and was
dropped; WorkManager not initialised, a query or enqueue of the client's background work that failed, or that work
failed by the app's `WorkerFactory`; parts a multipart upload left in S3 when its abort failed or S3 refused it, or
that the client stopped trying to abort after 7 days. Info lines say when a transfer first got no response during an
attempt that didn't run wholly while the app was visible on a usable network, so it retries uncounted; when a process
doesn't run WorkManager's workers, so its saved transfers run only while the app is visible; the first time a
background run waited 10 seconds for a client of its bucket in vain; and when `listTransfers` lists only this process's
transfers. Add a sink to see them:

```kotlin
// In Application.onCreate, before the first client is created.
AmplifyLogging.addSink(AndroidLogSink(LogLevel.Debug))
```

## Testing on a device

The unit tests can't show what a device does when the system ends the app, nor Doze or the standby buckets. Check the
app's set-up on a device or an emulator, on battery (`adb shell dumpsys battery unplug`, since charging lifts
JobScheduler's quotas).

**The system ends the app while transfers run.**

1. Use a debug build whose `Application.onCreate` creates the client and lists each bucket's transfers, logging each
   and its result, as `MyApplication` above does, with a sink for the client's debug log (see
   [Escape hatch and logging](#escape-hatch-and-logging)) and a WorkManager `Configuration` with
   `setMinimumLoggingLevel(Log.DEBUG)`, so that its job starts and stops are logged. Add a debug-only control that
   kills the process the way the low-memory killer does, once the app is hidden. Don't use Force stop or
   `adb shell am force-stop` instead: that cancels the app's background work until the user opens it.

   ```kotlin
   class DebugActivity : Activity() {
       // Set by a debug-only control.
       var killWhenHidden = false

       override fun onStop() {
           super.onStop()
           // A SIGKILL, as the low-memory killer sends: no callback runs, and nothing is saved.
           if (killWhenHidden) Process.killProcess(Process.myPid())
       }
   }
   ```

2. Start an upload larger than `multipartUploadThreshold` that lasts a minute or more, and a `downloadFile`, set the
   control, and press HOME 5 to 25 seconds after the upload's start, once the work's job runs (on API 24 it starts 1-5
   seconds after the upload): the process dies. On API 24 and 30, `adb shell pidof <package>` then prints nothing
   until step 3's restart; on API 34 and 36 the system starts the process again at once, and it prints a new PID.
3. Wait, without opening the app, and check:
   - logcat's ActivityManager "Start proc" line for the package: the system started the process again, 7-10 ms after
     its death on API 34 and 36, about 30 seconds later on API 24 and 30 (emulators);
   - WorkManager's debug lines, and the job history in `adb shell dumpsys jobscheduler <package>`: WorkManager stopped
     the job that started the process, 8-33 ms after its start;
   - on API 31 and later, a new expedited job for the client's work, started within about a second of the restart,
     where the old one had 25-47 seconds left to wait: the client created in `Application.onCreate` asked for the work
     to run now. On API 24-30, or after a kill later than about 25 seconds after the work was enqueued, the work was
     due by the restart, and WorkManager's own job for it started, with no new one;
   - the client's debug log: its warm start read the stores ("A client's warm start loads the stores of 2 of its 2
     buckets.": the launch-time `listTransfers` made the archive bucket's store, though both transfers are in the
     default bucket), and the default bucket's coordinator rebuilt them ("… loaded 2 saved transfers: it rebuilt 2, …");
   - the launch-time `listTransfers` code got the upload and the download, and logged their results as they finished.
4. Open the app. `listTransfers` returns what still runs: a result that went to the launch-time code in step 3 isn't
   listed again. A transfer listed then as finished, or one that starts its attempt again, means that step 3 didn't
   handle it: check that the client is created in `onCreate`, kept, and lists at launch. Check the object in S3 and
   the file at `local`.
5. With the client created lazily instead, repeat steps 2 and 3. No client asks for the work to run now, so the first
   run after the kill comes with the restart on API 24 and 30, about 30 seconds after the kill, and on 34 and 36 once
   WorkManager's backoff has passed, 30 seconds or more after the upload's start (about 50 s measured). It waits 10
   seconds ("… waited 10 s for a client of the bucket, so its hold run retries; …", at info) and retries. Opening the
   app, which creates the client, binds the transfers and asks for the work to run now.
6. **Before the first unlock,** with a direct-boot-aware debug build: a `directBootAware` `LOCKED_BOOT_COMPLETED`
   receiver, the client created in `Application.onCreate`, and an `Intent.ACTION_USER_UNLOCKED` receiver registered at
   run time that lists the bucket's transfers. Before the unlock, `Application.onCreate` only adds step 1's log sink and
   creates the client, which is safe here only because the upload's background work is cancelled and pruned below:
   configure Amplify, and list transfers, only once `UserManagerCompat.isUserUnlocked(context)` is true (the direct-boot
   rule). `onCreate` doesn't run again, so the unlock receiver configures Amplify, and calls `WorkManager.initialize`
   with step 1's `Configuration` if the build uses it, before it lists. With a `Configuration.Provider`, nothing may ask
   for WorkManager before the unlock. Start an upload, cancel and prune its background work from a debug control, set a
   lock PIN, `adb reboot`, and don't unlock: the process starts, logs "A client's warm start asks for nothing before the
   device's first unlock; …" at debug, and keeps running. Unlock: the list reads the store
   ("… loaded 1 saved transfers: …"), and the upload goes on. On API 34 and later the receiver may come late to a
   cached process.

A process with no transfer's background run attached, cached in the background, can also be ended with
`adb shell am kill <package>`; on API 24, `adb shell am kill --user 0 <package>`, since plain `am kill` there logs
"Invalid packageName" and kills nothing.

**Other conditions,** each with a hidden transfer under a background run (what the emulators measured is in brackets):

| Condition | Commands | What to see |
|---|---|---|
| Doze | `adb shell dumpsys deviceidle force-idle deep`, then `unforce` | An expedited first run carries on [34, 36]; a regular one stops, and the transfer shows `WAITING`. Bytes flow again within about 4 s of `unforce` [0.02-3.6 s] |
| Battery saver | `adb shell cmd power set-mode 1`, then `0` | As Doze; bytes flow again within a second [0.08-0.60 s] |
| Data Saver on a metered network | `adb shell svc wifi disable` on an emulator, then `adb shell cmd netpolicy set restrict-background true`, then `false` | The run stops, an expedited one too; transfers show `WAITING` within 2 s; bytes flow again within 0.1 s |
| A window ending in the rare bucket | `adb shell am set-standby-bucket <package> rare`, then `adb shell cmd jobscheduler timeout <package> <job ID>` | Transfers with no request in flight show `WAITING`, for up to about 30 minutes, or until the app is opened |
| A freeze with no background run | on API 34, `adb shell am freeze --sticky <package>` mid-PUT for 25 s and 60 s, then `adb shell am unfreeze --sticky <package>` | Every failure at the thaw is uncounted, S3's `400 RequestTimeout` included |
| A reboot, with a lock PIN | `adb reboot` | Transfers go on 3-7 s after the first unlock. A reboot within 10 s of the first transfer starting loses them until the app next starts |
| The app's `cancelAllWork()` | from the app, while a run holds the process | The run stops, and transfers wait until the next transfer, resume or bind, or the app's return to the foreground |

## Known limitations

- **Not yet checked on a physical device or on API 29.** Every background measurement above is from quiet emulators at
  API 24, 30, 31, 34, 35 and 36. Still to check on devices: a busy device's job limits, OEM freezers and start limits
  after a boot, Android 16's job quotas for an app that has transferred in the foreground for a long time, and a force
  stop, a Task Manager stop and a swipe from Recents on a Pixel and a Samsung. Physical devices' storage stacks, API 29,
  removable volumes and apps in legacy storage mode are unchecked for downloads into shared storage too.
- **After a window ends in a less active standby bucket,** the next background run can wait up to about 31 minutes, and
  transfers with no request in flight show `WAITING` meanwhile; they go on when the app is opened. On Android 12 to 14,
  a request in flight when a hidden app loses its background run runs on, into the freezer where one runs, and shows
  `IN_PROGRESS` until the thaw, then fails with S3's `RequestTimeout` and starts again.
- **An abrupt restart within about 10 seconds of background transfers starting** defers them to the app's next start.
- **One identity per bucket's transfers.** The store doesn't record which client or identity started a transfer, so a
  transfer read back from it runs with the first client of its bucket that binds, which can be another identity's (see
  [Transfers across process death](#transfers-across-process-death)).
- **A single PutObject that S3 stored just before the process died is sent again** once its transfer is read back
  from the store, paused or not, since the process never got S3's answer: the object is written twice, a second
  version in a versioned bucket, with a second event notification.
- **Before the device's first unlock,** a persisted transfer or a `listTransfers` call fails with
  `AmplifyS3ConfigurationException`, since WorkManager can't run until then; with a `Configuration.Provider`, it and a
  hidden `downloadData` initialise WorkManager instead, which crashes the process. Amplify Auth can't be configured
  until then either, so a client signed with its credentials is built only once the device is unlocked (see the
  direct-boot rule in [The app's rules](#the-apps-rules)).
- **A store file that exists but can never be opened** keeps the bucket's background work retrying, so WorkManager
  starts the app again and again, in the end every 5 hours, while the file stays.
- **A stalled download's pause or cancel** returns only at the HTTP engine's socket read timeout, about 30 seconds by
  default: a `downloadFile`'s cancel saves its record at once, but its result, and its hidden file's deletion, wait for
  that, while a cancelled `downloadData`'s array goes at once.
- **Upload progress can stand still briefly** while a small upload, or a part of 1 MiB or less, is sent again on a new
  connection.
- **After an upload's last byte,** the HTTP engine's socket timeouts, 30 seconds each by default, bound the wait for
  S3's answer, not the stall timeout, except for an empty file, whose wait the stall timeout watches: a shorter stall
  timeout fails it as stalled. A pause after the last byte can leave the upload paused though S3 stored the object, and
  a resume then sends it again, a second version in a versioned bucket; a cancel then ends the upload cancelled even if
  S3 has the object.
- **Nothing checks a single PUT's file as its body is read:** a file that grew is sent at its first check's size, and
  the upload completes with that size; one that shrank fails the attempt, and the next one fails the upload with
  `AmplifyS3LocalFileException`. A multipart upload checks the file again before its CompleteMultipartUpload, and a file
  that changed before then fails it, but one read back from the store that S3 has every part of completes without it.
- **Changed files on shared storage** (`/storage/emulated`, such as Download/) are found by size and modification time,
  plus the inode from Android 11. An edit that keeps the size and restores the modification time isn't found; from
  Android 11 neither is deleting a file and creating it again with the same size and time, and below Android 11 neither
  is a same-size replacement. On removable storage only size and modification time are compared. Edits within one
  timestamp tick, a few milliseconds, or one second on Android 7.0-8.0, can look like one. On Android 7-10 another app's
  edit to a shared file can stay invisible for a couple of seconds (1.7 s measured on 7.0). An OS update between a pause
  and a resume can make an unchanged file look changed once. On a FAT32 SD card or USB drive, a time-zone or daylight
  saving change and a remount, as at a reboot, can make an unchanged file look changed, and fail its upload: a paused
  one at its resume, and one read back from the store, paused or not, once the store is read (not measured).
- **A device clock more than 15 minutes off:** transfers recover by themselves within two immediate retries, but
  `getProperties`, and `getUrl` with `validateObjectExistence`, can fail with `AmplifyS3AccessDeniedException` until
  another request has taught the client S3's time, since a HEAD's error has no code to learn it from.
- **A request a proxy answers with 408 can be sent twice per attempt,** 8 times over four counted attempts, and twice
  more per uncounted one. OkHttp also sends a request again, once, after a 503 with `Retry-After: 0` and after a 421 on
  a coalesced HTTP/2 connection. The SDK's OkHttp engine can't turn this off.
- **Metadata:** of names that differ only in case, a single PutObject stores only the first in sorted order, the others
  dropped without an error, where a multipart upload refuses them; a printable-ASCII value comes back without spaces at
  either end.
- **A refused TLS certificate fails a transfer at once,** also on a captive portal's network before sign-in.
- **`configureClient`'s timeouts never reach transfers,** and its log mode reaches only their control requests.
- **The cap of 4 data requests per bucket** isn't measured on Android yet.
- **Shared media folders,** API 30 and later: a folder takes only names of its media type (`Pictures/` images, `DCIM/`
  images and video, `Movies/` video, `Music/` and the other audio folders audio, `Documents/` and `Download/` anything),
  another app's file there can't be replaced, and a download by path isn't in MediaStore until it is scanned, as
  [above](#downloadfile-into-shared-storage). On API 24's emulator, an app reading a file in external or shared storage
  while a download replaces it can read the wrong length; read `local` after `result()` returns.
- **A device crash** (a power loss or a kernel panic, not a process death) during a download into a shared folder on API
  30 and later can leave its hidden file owned by no app, which neither the app nor the client can delete; the download
  starts again from 0 under a new name. On API 34 and 36, a process death during a download's rename into a shared
  folder can make the next reader of the file get one `EIO` from `close()` after reading the whole file.
- **fsync's cost:** each download checkpoint, at most once per 8 MiB and at a pause, and each rename pays one `fsync`,
  1.1-6.8 ms at the median and up to 227 ms on API 24's app storage, on an I/O lane the bucket's transfers share.
- **`uploadData`'s room is checked, not reserved:** another writer can take it before the copy is written, and the
  upload then fails with `AmplifyS3LocalFileException`.
- **A damaged store's transfers are lost,** and a live `-wal` file of another bucket's store copied beside a store
  becomes its content, with no error.
- **The bundled SQLite driver** adds about 1.1-1.3 MiB per ABI to an install, and about 620-665 KiB per ABI to a
  download.
- **No foreground transfers:** the client starts no foreground service and no user-initiated job, so a long single PUT
  or part can't finish in the background (see [In the background](#in-the-background)).
- **`close()` doesn't wait** for a cancelled multipart upload's abort, an abort cleanup queued with the client, or a
  request in flight.
- **A cancel with no network,** or while the app is hidden with no background run, waits for a CompleteMultipartUpload
  or HeadObject that was already waiting for the network: `result()` returns once it is sent and answered, and the
  upload may still complete (see [Signing a user out](#signing-a-user-out)).
- **`copy`** copies a source of up to 5 GiB in one CopyObject, and sends no encryption header, so a destination bucket
  whose policy requires one refuses every copy with `AmplifyS3AccessDeniedException`.

## Working on the client

- `./gradlew :aws-storage-s3-client:testDebugUnitTest` runs the unit tests. The device tests, in `src/androidTest`,
  need a test backend's configuration: see [infra/README.md](infra/README.md).
- `NotYetImplementedGuardTest` fails if a stub that says it is one, by not-yet-implemented wording, `TODO(` or
  `NotImplementedError`, comes back into the sources, in code or a comment: reword a comment that isn't a stub.
  `ReadmeSamplesTest` checks this README's Kotlin samples against `ReadmeSamples.kt` in the device tests, which the
  device-test build compiles, and `InstallSnippetTest` its install lines against the release lane. PR Verification
  doesn't compile `src/androidTest`, so run `./gradlew :aws-storage-s3-client:assembleDebugAndroidTest` after changing a
  sample or an API one calls.
- The handle, a client context's user count, the coordinator registry and the progress counter are model-checked with
  Lincheck. Keep Lincheck out of Robolectric test classes, use at most 4 threads per scenario, and use neither
  `kotlin.concurrent.thread` nor `runBlocking` in a lambda scenario, which fail under Kover. The store's file lock is
  file I/O, which Lincheck refuses, so it has a stress test instead; Lincheck doesn't control the garbage collector, so
  the release of an unreferenced operation has a real-GC test.
