# AmplifyS3Client device-test backend

The device tests in `src/androidTest` run against a real S3 bucket. This file covers the backend they use, how to run
them locally, how CI gets their configuration, the lifecycle rule the bucket needs, and the dedicated test backend that
later suites need. Infrastructure code isn't committed: everything in `infra/` except this file is gitignored.

## The backend

Until the dedicated test backend exists, the tests use the V2 storage plugin's integration backend (`aws-storage-s3`),
through its Gen 2 `amplify_outputs.json`:

- `IntegClients` configures Amplify Auth from the file once per process and signs with the Cognito session's
  credentials. Nothing signs in, so they are a guest's, and so is the identity ID it gives the client.
- `AmplifyS3ClientConfiguration.fromAmplifyOutputs` reads the default bucket and region from the same file.
- V2's suites share the bucket and run at the same time, so every object a test touches is under its own
  `public/s3-client-integ/<UUID>/` (`TestPrefix`), and a test never lists outside it and removes nothing outside it. A
  path built from the guest's identity ID goes under the test's prefix too.

When `amplify_outputs.json` is missing, every test skips (JUnit `assumeTrue`), so the suite compiles and runs without
it; when the file is there but can't be used, the tests fail.

## Running the tests locally

1. Copy the V2 storage backend's two configuration files into this module. Where `scripts/pull_backend_config_from_s3`
   has set up the V2 suites, they are in `aws-storage-s3/src/androidTest/res/raw/`:

   ```bash
   mkdir -p aws-storage-s3-client/src/androidTest/res/raw
   cp aws-storage-s3/src/androidTest/res/raw/amplify_outputs.json \
     aws-storage-s3/src/androidTest/res/raw/credentials.json \
     aws-storage-s3-client/src/androidTest/res/raw/
   ```

   The tests read `amplify_outputs.json`. `credentials.json` holds the backend's two test users, for suites that sign
   in; none does yet. Both files are gitignored, in this module and at the root.
2. Start an emulator or connect a device (API 24 or later), then run the suite, or one class:

   ```bash
   ./gradlew :aws-storage-s3-client:connectedDebugAndroidTest
   ./gradlew :aws-storage-s3-client:connectedDebugAndroidTest \
     -Pandroid.testInstrumentationRunnerArguments.class=com.amplifyframework.storage.s3.client.S3ClientSmokeTest
   ```

Each test runs in a new process with its app data cleared, so each one configures Amplify again.

## Writing a device test

- Extend `S3DeviceTestBase`, and use no backtick names (AGENTS.md). It keeps `DeviceFarmTestBase`'s retry of a test
  that fails on one of Device Farm's DNS failures, and its JUnit `Timeout` rule fails an attempt still running after 3
  minutes. That ends a hang cancellation can't reach, such as an Amplify Auth callback that never comes: the
  credentials and identity ID from `IntegClients` wait on Amplify Auth, which ignores cancellation.
- Write each test as `fun name() = deviceTest { … }`. It runs the body on `Dispatchers.Default` within
  `runTest(timeout = DEVICE_TEST_TIMEOUT)`, so every delay and timeout in it is real time. In a plain `runTest` body
  they are virtual, the SDK's own included: its retries after a throttling error go out back to back, and an
  `attemptTimeout` or `callTimeout` set through `configureClient` fires at once.
- Build clients with `IntegClients.client { … }`.
- Read a client API's `Result` with `valueOrFail()` or `errorOrFail<E>()` (`S3Results.kt`), not `shouldBeSuccess()`.
  They fail the test with the error underneath the client's redacted cause as the cause. `DeviceFarmTestBase`'s rule
  retries only a failure with an `UnknownHostException` in its cause chain, which a redacted cause names but doesn't
  hold.
- Put every object under a `TestPrefix.create()`, and run the test's requests inside its `cleaningUp`, which then
  deletes whatever is under the prefix. It cleans up after a failure too, a cancelled or timed-out test included, within
  30 seconds. A test may read a key outside its prefix, or try to remove one, only at a random key where nothing can
  be stored and the guest may not delete: `getPropertiesOfAMissingKeyInAnotherIdentitysPrivateAreaIsAccessDenied`
  reads the private area of an identity ID that no one has, and `aKeyTheGuestMayNotRemoveIsAFailure` tries a key under
  `protected/`.
- Poll with `Await` instead of sleeping. A run that can't show what it tests, such as a transfer that ends before it
  can be paused, skips with `assumeTrue` instead of failing.
- The whole suite must finish within Device Farm's 30-minute job timeout (`scripts/run_test_in_devicefarm.sh`).

## CI

`configuration/instrumentation-tests.gradle` registers the module (`'aws-storage-s3-client': 'NONE'`: no Gen 1 app),
which gives it a `runTestsInDeviceFarm` task. Whether the PR integration job runs a module registered only in a pull
request, or reads `main`'s list or one kept outside the repo, isn't known yet; the first integration run after this
registration settles it. CI gets configuration files from `scripts/pull_backend_config_from_s3`, which downloads each
path it lists from the integration-test configuration bucket and links it into the module. This module's two paths
aren't listed yet, because their objects don't exist, so wherever CI runs the tests, they skip.

A skipped run doesn't look like one in CI's report. `scripts/python/generate_df_testrun_report.py` counts only passed
and failed tests: it lists the skipped test as PASSED in the run's JUnit report, then fails on a division by zero when
it computes the run's metrics. Only the Device Farm job's `instrument.log` shows the skip
(`INSTRUMENTATION_STATUS_CODE: -4`).

To turn the tests on:

1. The configuration bucket's owners copy the V2 storage objects `aws-storage-s3/src/androidTest/res/raw/amplify_outputs.json`
   and `aws-storage-s3/src/androidTest/res/raw/credentials.json` to the same names under
   `aws-storage-s3-client/src/androidTest/res/raw/`.
2. Then, and not before, add those two paths to the script's list. The script downloads in the background and a bare
   `wait` ignores failures, so a path whose object is missing leaves a dangling link instead of failing the step.

## Lifecycle rule for the test prefix

A test deletes what it wrote, also after it fails or times out. But a run that crashes, a test that the 3-minute rule
ends, and a cleanup that fails all leave objects behind, and an interrupted multipart upload leaves parts that S3
keeps, and bills, until they're aborted. The bucket the tests use needs a lifecycle rule on
`public/s3-client-integ/` that expires objects, older versions and incomplete multipart uploads after a day. Nothing
else is under that prefix, so the rule doesn't touch V2's objects:

```json
{
  "Rules": [
    {
      "ID": "s3-client-integ",
      "Filter": { "Prefix": "public/s3-client-integ/" },
      "Status": "Enabled",
      "Expiration": { "Days": 1 },
      "NoncurrentVersionExpiration": { "NoncurrentDays": 1 },
      "AbortIncompleteMultipartUpload": { "DaysAfterInitiation": 1 }
    }
  ]
}
```

`aws s3api put-bucket-lifecycle-configuration` replaces a bucket's whole configuration, so add this rule to the
bucket's existing rules (`aws s3api get-bucket-lifecycle-configuration`) instead of applying it alone. The V2 bucket is
deployed outside this repo, so its owners add the rule; the dedicated backend's buckets need it from the start.

## The dedicated test backend (not created yet)

Later suites need what V2's backend lacks, so the pull request that added this file asks the CI owners for a dedicated
backend. Until it exists, the cases that need it skip with `assumeTrue`: a customer-managed KMS key, a cancelled
multipart upload that leaves no upload behind, and a second region. It needs:

- A Gen 2 app with V2's access paths (`public/`, `protected/{identity}/`, `private/{identity}/`), guest access, and two
  test users, in `credentials.json`'s shape: `{"credentials": [{"username": "…", "password": "…"}, …]}`.
- Transfer Acceleration on the primary bucket.
- A second bucket in another region, listed in `storage.buckets`, with versioning on.
- A customer-managed KMS key that only the identity pool's two roles can use: `kms:GenerateDataKey` and `kms:Decrypt`,
  with `kms:ViaService` set to `s3.<region>.amazonaws.com`. Its ID goes in the app's `amplify_outputs.json` as
  `custom.s3_client_integ.customer_managed_key_id` (`backend.addOutput({ custom: … })`), which
  `IntegConfig.customerManagedKeyId()` reads; without it the customer-managed-key test skips.
- On those two roles, `s3:AbortMultipartUpload` and `s3:ListMultipartUploadParts` on the same paths, and
  `s3:ListBucketMultipartUploads` on each bucket. S3 has no `s3:prefix` condition for that action, so the grant can't
  be limited to `public/s3-client-integ/`, where the tests list uploads: any identity, guests included, can list the key
  of every in-progress upload in the bucket. That is acceptable only because these buckets hold nothing but test data,
  so never add the grant on a shared bucket such as V2's.
- The lifecycle rule above, on both buckets.

Its `amplify_outputs.json` and `credentials.json` then replace this module's two configuration objects.
