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

import com.amplifyframework.api.graphql.GraphQLRequest

/**
 * Issues the follow-up request a lazily-loaded relationship needs.
 *
 * A deserialized lazy reference has to be able to query, but it is produced by a Gson instance that is
 * built while the client is still being constructed. This one-method seam is what keeps the two apart:
 * the client supplies an implementation that routes back through its own send path, and nothing in the
 * deserialization layer holds a client.
 *
 * Implementations report failure by throwing [AppSyncException].
 */
internal interface AppSyncModelLoader {
    suspend fun <M> load(request: GraphQLRequest<M>): M?
}
