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

package com.amplifyframework.cognito.contextdata

import java.util.Base64
import org.json.JSONObject

/** The parts of one piece of encoded user context data. */
internal class DecodedContextData(val version: String, val signature: String, val payloadString: String) {
    val payload = JSONObject(payloadString)
    val username: String = payload.getString("username")
    val userPoolId: String = payload.getString("userPoolId")
    val timestamp: String = payload.getString("timestamp")
    val contextData: JSONObject = payload.getJSONObject("contextData")
}

internal fun decodeContextData(encoded: String): DecodedContextData {
    val json = JSONObject(String(Base64.getMimeDecoder().decode(encoded)))
    return DecodedContextData(
        version = json.getString("version"),
        signature = json.getString("signature"),
        payloadString = json.getString("payload")
    )
}
