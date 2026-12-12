package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readInt
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeInt
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import org.danbrough.klog.logger

internal val logNet = logger("KATTY_NET")

suspend inline fun <reified T> ByteReadChannel.readLengthPrefixed(format: BinaryFormat): T? {
  // Check if at least 4 bytes are available for the Int length prefix
  if (!awaitContent(4)) return null
  val length = readInt()
  val bytes = readByteArray(length)
  return format.decodeFromByteArray<T>(bytes)
}

suspend fun ByteReadChannel.readKattyMessage(format: BinaryFormat) =
  readLengthPrefixed<KattyMessage>(format)

suspend inline fun <reified T> ByteWriteChannel.writeLengthPrefixed(format: BinaryFormat, o: T) {
  val bytes = format.encodeToByteArray<T>(o)
  writeInt(bytes.size)
  writeByteArray(bytes)
}

suspend fun ByteWriteChannel.writeKattyMessage(format: BinaryFormat, o: KattyMessage) =
  writeLengthPrefixed(format, o)


/**
 * Default [HttpClientEngineFactory]
 */
expect fun ktorClientFactory(): HttpClientEngineFactory<*>

/**
 * Default [HttpClientEngineFactory]
 */
expect fun HttpClientConfig<HttpClientEngineConfig>.clientEngineConfig()

