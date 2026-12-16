package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.ktor.network.sockets.SocketAddress
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readInt
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeInt
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import org.danbrough.klog.logger

val logNet = logger("KATTY_NET")


suspend inline fun <reified T> ByteWriteChannel.writeLengthPrefixed(format: BinaryFormat, o: T) {
  val bytes = format.encodeToByteArray<T>(o)
  writeInt(bytes.size)
  writeByteArray(bytes)
}

suspend fun ByteWriteChannel.writeKattyMessage(format: BinaryFormat, o: KattyMessage) =
  writeLengthPrefixed(format, o)


// --- Framing with 0-byte Heartbeat support ---

suspend inline fun <reified T> ByteReadChannel.readLengthPrefixed(format: BinaryFormat): T? {
  while (true) {
    if (!awaitContent(4)) return null
    val length = readInt()
    if (length == 0) continue // Ignore 0-length heartbeat frame
    val bytes = readByteArray(length)
    return format.decodeFromByteArray<T>(bytes)
  }
}


open class KattySession<T>(
  val incoming: ReceiveChannel<T>,
  val outgoing: SendChannel<T>,
  val remoteAddress: SocketAddress,
  private val onClose: () -> Unit,
) {
  suspend inline fun send(msg: T) = outgoing.send(msg)
  fun close() = onClose()
}
