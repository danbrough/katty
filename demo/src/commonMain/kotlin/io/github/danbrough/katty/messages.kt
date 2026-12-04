package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.kattySerializersModule
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json


fun demoSerializersModule() = kattySerializersModule<KattyMessage>()

val cbor = Cbor {
  serializersModule = demoSerializersModule()
}

val json = Json {
  serializersModule = demoSerializersModule()
}
