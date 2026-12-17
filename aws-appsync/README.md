<img src="https://s3.amazonaws.com/aws-mobile-hub-images/aws-amplify-logo.png" alt="AWS Amplify" width="225">

---

# AWS AppSync Client for Android

`aws-appsync` is a standalone client for [AWS AppSync](https://docs.aws.amazon.com/appsync/latest/devguide/what-is-appsync.html)
GraphQL APIs. It sends queries and mutations over HTTP and runs subscriptions over a WebSocket.

Unlike the Amplify API category, it is not a singleton or a plugin: you create an
`AmplifyAppSyncClient` for each API you talk to, and you don't need to call `Amplify.configure`.

> [!WARNING]
> This module is experimental. Every public type is annotated `@ExperimentalAmplifyApi` and may change
> without a major version bump. Opt in with `@OptIn(ExperimentalAmplifyApi::class)`.

## Installation

```kotlin
implementation("com.amplifyframework:aws-appsync:<amplify version>")
```

The module exposes `aws-api-appsync` as an API dependency. That gives you `GraphQLRequest`,
`GraphQLResponse`, and the `ModelQuery`, `ModelMutation` and `ModelSubscription` helpers for
code-generated models.

## Creating a client

```kotlin
val client = AmplifyAppSyncClient(
    AmplifyAppSyncClient.Configuration {
        endpoint = "https://xxx.appsync-api.us-east-1.amazonaws.com/graphql"
        authorization = AppSyncAuthorization.Single(AppSyncClientAuthorizer.ApiKey("da2-xxx"))
    }
)
```

The client infers the region from standard endpoints in the commercial, China and GovCloud
partitions. A custom domain doesn't include the region, so set `region` yourself.

To add interceptors, timeouts or certificate pinning, use `httpClientConfigurator` and
`webSocketClientConfigurator`. Each receives the `OkHttpClient.Builder` the client is about to build:

```kotlin
AmplifyAppSyncClient.Configuration {
    endpoint = "..."
    authorization = ...
    httpClientConfigurator = { it.callTimeout(10, TimeUnit.SECONDS) }
}
```

From Java, use the builder:

```java
AmplifyAppSyncClient.Configuration configuration = AmplifyAppSyncClient.Configuration.builder()
    .endpoint("https://xxx.appsync-api.us-east-1.amazonaws.com/graphql")
    .authorization(new AppSyncAuthorization.Single(new AppSyncClientAuthorizer.ApiKey("da2-xxx")))
    .build();
```

The client's operations are `suspend` functions and `Flow`s, so they're meant to be called from Kotlin.

Call `close()` when you're done with a client. It cancels in-flight requests and ends active
subscriptions. A closed client can't be reused: every later operation fails with
`AppSyncInvalidConfigException`.

## Authorization

There's an authorizer for each AppSync auth mode:

| Mode | Authorizer |
|---|---|
| API key | `AppSyncClientAuthorizer.ApiKey("da2-xxx")`, or `ApiKey { fetchKey() }` to rotate the key |
| Amazon Cognito User Pools | `AppSyncClientAuthorizer.UserPools { fetchToken() }` |
| OpenID Connect | `AppSyncClientAuthorizer.Oidc { fetchToken() }` |
| AWS Lambda | `AppSyncClientAuthorizer.Lambda { fetchToken() }` |
| AWS IAM | `AppSyncClientAuthorizer.Iam(credentialsProvider)` |

The client calls the token lambdas before every request, so return a fresh token each time rather
than caching one. With Amplify Auth, that looks like this:

```kotlin
AppSyncClientAuthorizer.UserPools {
    val session = Amplify.Auth.fetchAuthSession() as AWSCognitoAuthSession
    session.userPoolTokensResult.value?.accessToken ?: error("Not signed in")
}

AppSyncClientAuthorizer.Iam(CognitoCredentialsProvider().toAwsCredentialsProvider())
```

### Multiple auth modes

With `AppSyncAuthorization.Multi`, the client chooses a mode for each request:

```kotlin
authorization = AppSyncAuthorization.Multi(
    defaultAuthMode = AppSyncAuthMode.API_KEY,
    authorizers = listOf(
        AppSyncClientAuthorizer.ApiKey("da2-xxx"),
        AppSyncClientAuthorizer.UserPools { fetchToken() }
    )
)
```

It picks the mode in this order:

1. A per-request override, set with `authorizationType` on an `AppSyncGraphQLRequest`. The client
   uses only that mode. If you haven't configured an authorizer for it, the request fails with
   `AppSyncProviderNotConfiguredException` and isn't sent.
2. The model's `@auth` rules, in priority order. If AppSync rejects a mode, the client tries the next
   one. When every mode fails, the client returns `AppSyncAuthExhaustedException`, which lists the
   modes it tried.
3. `defaultAuthMode`, for requests with no `@auth` rules, such as raw GraphQL documents.

For a subscription to a model with owner-based rules, the client adds the owner argument AppSync
requires, read from the User Pools or OIDC token.

## Queries and mutations

`query` and `mutate` return a `Result` instead of throwing:

```kotlin
when (val result = client.query(ModelQuery[Todo::class.java, "todo-id"])) {
    is Result.Success -> {
        val response = result.data          // GraphQLResponse<Todo>
        response.data                       // null if the item does not exist
        response.errors                     // GraphQL errors AppSync returned with the data
    }
    is Result.Failure -> handle(result.error) // AppSyncException
}

client.mutate(ModelMutation.create(Todo.builder().name("Write README").build()))
```

A response that carries both data and GraphQL errors comes back as a `Result.Success`, with both
available. A request that fails outright comes back as a `Result.Failure`. Coroutine cancellation is
never wrapped: it propagates as usual.

For a raw GraphQL document, pass a `SimpleGraphQLRequest` with the document, its variables and the
response type.

## Subscriptions

`subscribe` returns a cold `Flow`. The client opens its WebSocket on the first subscription and shares
it with every later one. Cancelling the collecting coroutine unsubscribes.

```kotlin
client.subscribe(ModelSubscription.onCreate(Todo::class.java)).collect { event ->
    when (event) {
        SubscriptionEvent.Connecting -> Unit
        SubscriptionEvent.Connected -> Unit        // AppSync acknowledged the subscription
        is SubscriptionEvent.Data -> show(event.response.data)
    }
}
```

The flow completes normally when AppSync completes the subscription. It throws an `AppSyncException`
if the subscription fails, for example when registration is rejected, the connection drops, or AppSync
doesn't acknowledge it in time. GraphQL errors inside a data message are delivered on that message's
response and don't end the flow.

The client doesn't reconnect automatically. To resume after a failure, collect the flow again.

`client.events` reports the state of the shared connection: `ConnectionState.Connecting`, `Connected`,
or `Disconnected(cause)`. The cause is null when the client disconnected on purpose.

## Lazy loading

With code-generated models that use lazy references (`LazyModelReference` and `LazyModelList`), the
client loads related models on demand. Each load is a normal request, with the same authorization and
retry behavior. The client finds your models through the codegen-generated
`com.amplifyframework.datastore.generated.model.AmplifyModelProvider`, so codegen has to have run in
the consuming app.

## Errors

Every failure is an `AppSyncException`. It's a sealed hierarchy, so you can handle a whole category or
a single case:

| Category | Examples |
|---|---|
| `AppSyncAuthException` | `AppSyncUnauthorizedException`, `AppSyncAuthExhaustedException`, `AppSyncTokenFetchException`, `AppSyncProviderNotConfiguredException` |
| `AppSyncConfigurationException` | `AppSyncInvalidConfigException`, `AppSyncEndpointResolutionException` |
| `AppSyncResponseException` | `AppSyncGraphQLErrorException`, `AppSyncDeserializationException` |
| `AppSyncSubscriptionException` | `AppSyncConnectionException`, `AppSyncTimeoutException`, `AppSyncSubscriptionLimitExceededException` |
| `AppSyncRequestException` | `AppSyncValidationException` |
| Direct subclasses of `AppSyncException` | `AppSyncRateLimitExceededException`, `AppSyncNetworkException`, `AppSyncUnknownException` |

Each exception carries a `message`, a `recoverySuggestion`, and its `cause` when there is one.

## Contributing

- [CONTRIBUTING.md](../CONTRIBUTING.md)

## Security

See [CONTRIBUTING](../CONTRIBUTING.md#security-issue-notifications) for more information.

## License

This project is licensed under the Apache-2.0 License.
