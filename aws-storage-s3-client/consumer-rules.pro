# S3ErrorMapper matches the SDK's deserialization failure by this name, so an unreadable response isn't an unknown error.
-keepnames class aws.smithy.kotlin.runtime.serde.DeserializationException
