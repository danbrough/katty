package io.github.danbrough.katty

import io.github.danbrough.katty.messages.kattyDefaultSerializersModule
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json


val demoSerializersModule = kattyDefaultSerializersModule()

val cbor = Cbor {
  serializersModule = demoSerializersModule
}.compressed()

val json = Json {
  serializersModule = demoSerializersModule
}
