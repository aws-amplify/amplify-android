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

// The constructor's checks on bucket names and regions; bucket resolution applies them to fromBucketInfo too.

/**
 * The 26 code points of Swift's `CharacterSet.whitespacesAndNewlines`, so both clients refuse the same values;
 * `Char.isWhitespace()` is another set (it adds U+001C to U+001F and lacks U+0085 and U+200B).
 */
internal val swiftWhitespace: Set<Char> = (
    (0x0009..0x000D) + listOf(0x0020, 0x0085, 0x00A0, 0x1680) + (0x2000..0x200B) +
        listOf(0x2028, 0x2029, 0x202F, 0x205F, 0x3000)
    ).map(::Char).toSet()

/** Whether this is empty or holds only [swiftWhitespace]. */
internal fun String.isBlankName(): Boolean = all { it in swiftWhitespace }

/** Whether this holds a [swiftWhitespace] character. */
internal fun String.hasWhitespace(): Boolean = any { it in swiftWhitespace }

/** Whether this holds an ISO control character: C0 (U+0000 to U+001F), DEL (U+007F) or C1 (U+0080 to U+009F). */
internal fun String.hasControlCharacter(): Boolean = any { it.isISOControl() }

/** Whether every character is a lowercase ASCII letter, a digit or a hyphen, as in every AWS region's name. */
internal fun String.hasOnlyRegionCharacters(): Boolean = all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
