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
package com.amplifyframework.appsync.testutils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.appsync.AmplifyAppSyncClient
import com.amplifyframework.appsync.AppSyncAuthorization
import com.amplifyframework.appsync.AppSyncClientAuthorizer
import org.json.JSONObject
import org.junit.Assume.assumeTrue

/**
 * The deployed AppSync APIs these tests run against.
 *
 * The client's e2e tests reuse the backends the `aws-api` plugin's instrumented tests already run
 * against, so this module provisions no backend of its own: `scripts/pull_backend_config_from_s3`
 * links the plugin's config files into this module's `src/androidTest/res/raw/` (gitignored).
 *
 * - `amplifyconfiguration` — Gen1 config holding several APIs, keyed by name under
 *   `api.plugins.awsAPIPlugin`.
 * - `amplifyconfigurationlazy` — the lazy-loading API, [LAZY], whose schema is the one the models in
 *   `com.amplifyframework.datastore.generated.model` were generated from.
 * - `awsconfiguration` and `credentials` — the Cognito user pool, identity pool and user that the
 *   User Pools and IAM tests sign in with. See [TestCognito].
 *
 * A test whose resource is absent is skipped rather than failed, so a lane with no provisioned configs
 * stays green. A resource that is present but malformed, or that lacks the named API, fails the test.
 */
internal object TestBackends {
    const val EVENTS_API_KEY = "eventsApi"
    const val EVENTS_USER_POOLS = "eventsApiWithUserPools"
    const val EVENTS_IAM = "eventsApiWithIam"
    const val PERSON = "personApi"
    const val PROJECT = "projectApi"
    const val BLOG = "blogApi"
    const val LAZY = "lazyapiintegtests"

    private const val CONFIG = "amplifyconfiguration"
    private const val LAZY_CONFIG = "amplifyconfigurationlazy"

    /** Coordinates of the API named [apiName]. Skips the calling test when its config is absent. */
    fun api(apiName: String): TestApi {
        val resource = if (apiName == LAZY) LAZY_CONFIG else CONFIG
        val api = rawJsonOrSkip(resource)
            .getJSONObject("api")
            .getJSONObject("plugins")
            .getJSONObject("awsAPIPlugin")
            .getJSONObject(apiName)
        return TestApi(
            name = apiName,
            endpoint = api.getString("endpoint"),
            region = api.getString("region"),
            apiKey = api.optString("apiKey").takeIf { it.isNotBlank() }
        )
    }

    /** Reads the raw JSON resource [name], skipping the calling test when it is not provisioned. */
    fun rawJsonOrSkip(name: String): JSONObject {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = context.resources.getIdentifier(name, "raw", context.packageName)
        assumeTrue("The $name raw resource is not provisioned, so this test cannot run.", id != 0)
        val text = context.resources.openRawResource(id).bufferedReader().use { it.readText() }
        return JSONObject(text)
    }
}

/** One deployed API. [apiKey] is null for an API whose default mode is not API key. */
internal data class TestApi(val name: String, val endpoint: String, val region: String, val apiKey: String?) {

    /** A client authorized with this API's key. */
    fun apiKeyClient(): AmplifyAppSyncClient {
        val key = requireNotNull(apiKey) { "$name has no API key in its configuration." }
        return client(AppSyncAuthorization.Single(AppSyncClientAuthorizer.ApiKey(key)))
    }

    fun client(authorization: AppSyncAuthorization): AmplifyAppSyncClient = AmplifyAppSyncClient(
        AmplifyAppSyncClient.Configuration {
            endpoint = this@TestApi.endpoint
            region = this@TestApi.region
            this.authorization = authorization
        }
    )
}
