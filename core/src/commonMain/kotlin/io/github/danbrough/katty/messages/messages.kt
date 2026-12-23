package io.github.danbrough.katty.messages

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.Polymorphic
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.StringFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.plus
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import kotlinx.serialization.serializer
import kotlin.reflect.KClass


interface KattyRequestMessage
interface KattyResponseMessage

@Serializable
abstract class KattyMessage()

interface BinaryCodec<T> {
  fun encode(o: T): ByteArray
  fun decode(bytes: ByteArray): T
}

object PlainTextCodec : BinaryCodec<String> {
  override fun encode(o: String): ByteArray = o.encodeToByteArray()

  override fun decode(bytes: ByteArray): String = decode(bytes)
}

inline fun <reified T> BinaryFormat.toCodec(): BinaryCodec<T> = object : BinaryCodec<T> {
  override fun encode(o: T): ByteArray = encodeToByteArray(o)

  override fun decode(bytes: ByteArray): T = decodeFromByteArray(bytes)
}

@SerialName("RESULT")
@Serializable
data class ResultMessage(val success: Boolean, val message: String? = null) : KattyMessage() {
  companion object {
    val SUCCESS = ResultMessage(true)

    fun error(message: String? = null) = ResultMessage(false, message)
  }
}


interface KattyRequest {
  val requestID: String
  val data: KattyMessage
}

@SerialName("Exit")
@Serializable
data object Exit : KattyMessage()


interface KattyPayload

@Serializable
@SerialName("DATA")
data class Data(
  @Polymorphic val payload: KattyPayload
) : KattyMessage() {
  inline fun <reified T : KattyPayload> payloadOrNull(): T? = payload as? T

  inline fun <reified T : KattyPayload> requirePayload(): T = payload as? T
    ?: error("Expected payload of type ${T::class.simpleName}, but got ${payload::class.simpleName}")
}

@OptIn(InternalSerializationApi::class)
fun <T : KattyMessage> kattySerializersModule(messages: List<KClass<out T>> = emptyList()) =
  SerializersModule {
    polymorphic(KattyMessage::class) {
      subclass(ResultMessage::class)
      subclass(Data::class)
      subclass(Exit::class)
      for (message in messages) {
        @Suppress("UNCHECKED_CAST") subclass(message as KClass<KattyMessage>, message.serializer())
      }
    }
    polymorphic(KattyPayload::class) {}
  }


fun kattyDefaultSerializersModule() = kattySerializersModule<KattyMessage>()

@OptIn(InternalSerializationApi::class)
fun <T : KattyMessage> SerializersModule.withKattyMessages(vararg messages: KClass<out T>): SerializersModule =
  this + SerializersModule {
    polymorphic(KattyMessage::class) {
      messages.forEach {
        @Suppress("UNCHECKED_CAST") subclass(it as KClass<KattyMessage>, it.serializer())
      }
    }
  }

@OptIn(InternalSerializationApi::class)
fun <P : KattyPayload> SerializersModule.withKattyPayloads(vararg payloads: KClass<out P>): SerializersModule =
  this + SerializersModule {
    polymorphic(KattyPayload::class) {
      payloads.forEach {
        @Suppress("UNCHECKED_CAST") subclass(it as KClass<KattyPayload>, it.serializer())
      }
    }
  }


fun KattyMessage.asJson(stringFormat: StringFormat): String =
  stringFormat.encodeToString(PolymorphicSerializer(KattyMessage::class), this)

fun KattyMessage.asBinary(binaryFormat: BinaryFormat): ByteArray =
  binaryFormat.encodeToByteArray(PolymorphicSerializer(KattyMessage::class), this)

