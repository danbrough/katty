package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readInt
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeInt
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray


suspend fun ByteReadChannel.readLengthPrefixed(format: BinaryFormat): KattyMessage? {
  // Check if at least 4 bytes are available for the Int length prefix
  if (!awaitContent(4)) return null
  val length = readInt()

  val bytes = readByteArray(length)
  return format.decodeFromByteArray<KattyMessage>(bytes).also {
    println("read message: $it of size $length")
  }
}

suspend fun ByteWriteChannel.writeLengthPrefixed(format: BinaryFormat, o: KattyMessage) {
  val bytes = format.encodeToByteArray(o)
  writeInt(bytes.size)
  writeByteArray(bytes)
}